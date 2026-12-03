package vip.mate.tool.mcp.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CwdAwareStdioClientTransportTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final ProcessBuilder builder = mock(ProcessBuilder.class);
    private final Process child = mock(Process.class);
    private final CwdAwareStdioClientTransport transport = new CwdAwareStdioClientTransport(
            ServerParameters.builder("fixture").build(), new JacksonMcpJsonMapper(new ObjectMapper()), null) {
        @Override
        protected ProcessBuilder getProcessBuilder() {
            return builder;
        }
    };

    CwdAwareStdioClientTransportTest() throws Exception {
        when(builder.environment()).thenReturn(new HashMap<>());
        when(builder.start()).thenReturn(child);
        when(child.getInputStream()).thenReturn(InputStream.nullInputStream());
        when(child.getErrorStream()).thenReturn(InputStream.nullInputStream());
        when(child.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        when(child.onExit()).thenReturn(new CompletableFuture<>());
        when(child.isAlive()).thenReturn(true);
        when(child.waitFor(2, TimeUnit.SECONDS)).thenReturn(true);
    }

    @Test
    void concurrentRequestsReachTheOutboundSinkExactlyOnce() throws Exception {
        var first = new McpSchema.JSONRPCRequest("2.0", "tools/call", 1, null);
        var second = new McpSchema.JSONRPCRequest("2.0", "tools/call", 2, null);
        var writingFirst = new CountDownLatch(1);
        var releaseFirst = new CompletableFuture<Void>();
        var sendingSecond = new CountDownLatch(1);
        var outbound = (Sinks.Many<?>) ReflectionTestUtils.getField(transport, "outboundSink");
        assertNotNull(outbound);
        var received = outbound.asFlux().doOnNext(message -> {
            if (first.equals(message)) {
                writingFirst.countDown();
                releaseFirst.orTimeout(10, TimeUnit.SECONDS).join();
            }
        }).collectList().toFuture();

        try (var senders = Executors.newFixedThreadPool(2)) {
            var firstSend = senders.submit(() -> transport.sendMessage(first).block(TIMEOUT));
            try {
                assertTrue(writingFirst.await(10, TimeUnit.SECONDS));
                var secondSend = senders.submit(() -> {
                    sendingSecond.countDown();
                    return transport.sendMessage(second).block(TIMEOUT);
                });
                assertTrue(sendingSecond.await(10, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> secondSend.get(200, TimeUnit.MILLISECONDS));
                releaseFirst.complete(null);
                firstSend.get(10, TimeUnit.SECONDS);
                secondSend.get(10, TimeUnit.SECONDS);
                assertEquals(Sinks.EmitResult.OK, outbound.tryEmitComplete());
                assertEquals(List.of(first, second), received.get(10, TimeUnit.SECONDS));
            } finally {
                releaseFirst.complete(null);
                received.cancel(false);
                transport.closeGracefully().block(TIMEOUT);
            }
        }
    }

    @Test
    void aSecondSubscriptionCannotReuseAnActiveOrRetiredTransport() throws Exception {
        Mono<Void> connect = transport.connect(Function.identity());
        try {
            connect.block(TIMEOUT);
            assertThrows(IllegalStateException.class, () -> connect.block(TIMEOUT));
        } finally {
            transport.closeGracefully().block(TIMEOUT);
        }
        assertThrows(IllegalStateException.class, () -> connect.block(TIMEOUT));
        verify(builder).start();
        verify(child).destroy();
    }

    @Test
    void closingDuringProcessCreationReapsTheNewChild() throws Exception {
        var starting = new CountDownLatch(1);
        var releaseStart = new CountDownLatch(1);
        when(builder.start()).thenAnswer(call -> {
            starting.countDown();
            assertTrue(releaseStart.await(10, TimeUnit.SECONDS));
            return child;
        });
        var connected = transport.connect(Function.identity()).toFuture();
        try {
            assertTrue(starting.await(10, TimeUnit.SECONDS));
            var closed = transport.closeGracefully().toFuture();
            releaseStart.countDown();
            closed.get(10, TimeUnit.SECONDS);
            var error = assertThrows(ExecutionException.class, () -> connected.get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, error.getCause());
            verify(builder).start();
            verify(child).destroy();
        } finally {
            releaseStart.countDown();
            transport.closeGracefully().block(TIMEOUT);
        }
    }
}
