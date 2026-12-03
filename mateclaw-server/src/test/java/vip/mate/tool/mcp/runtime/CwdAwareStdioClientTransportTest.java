package vip.mate.tool.mcp.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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
