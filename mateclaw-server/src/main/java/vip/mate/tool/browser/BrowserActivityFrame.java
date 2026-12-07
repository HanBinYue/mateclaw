package vip.mate.tool.browser;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import lombok.extern.slf4j.Slf4j;

/** Visible activity indicator in a browser context owned by the agent. */
@Slf4j
public final class BrowserActivityFrame {
    private static final String INSTALL = """
            (() => {
              if (window !== window.top || !(document instanceof HTMLDocument)) return;
              const key = Symbol.for('mateclaw.browserActivityFrame');
              if (document[key]) return;
              const host = document.createElement('mateclaw-activity-frame');
              host.setAttribute('data-mateclaw-overlay', '');
              host.setAttribute('aria-hidden', 'true');
              host.inert = true;
              const shadow = host.attachShadow({mode: 'closed'});
              const sheet = new CSSStyleSheet();
              // The phase can be registered already when the user hands the same page back to the agent.
              try {
                CSS.registerProperty({name: '--mateclaw-orbit-angle', syntax: '<angle>', inherits: true, initialValue: '0deg'});
              } catch (error) { if (error.name !== 'InvalidModificationError') throw error; }
              sheet.replaceSync(`
                :host {
                  all: initial;
                  display: block !important; position: fixed !important; inset: 0 !important;
                  pointer-events: none !important; z-index: 2147483647 !important;
                  border-radius: 9px; box-shadow: inset 0 0 11px 2px rgb(90 118 255 / 48%);
                  animation: mateclaw-orbit 3.8s linear infinite;
                }
                span {
                  position: absolute; inset: 0; padding: 5px; border-radius: inherit;
                  background: conic-gradient(from var(--mateclaw-orbit-angle),
                    #635bff, #50ddff 17%, #e8ffff 23%, #2479ff 30%, #774bf6 52%,
                    #fc7ed9 66%, #fbe5ff 72%, #9860ff 79%, #635bff);
                  mask: linear-gradient(#000 0 0) content-box, linear-gradient(#000 0 0);
                  mask-composite: exclude;
                }
                @keyframes mateclaw-orbit { to { --mateclaw-orbit-angle: 360deg; } }
                @media (prefers-reduced-motion: reduce) { :host { animation: none; } }
              `);
              shadow.adoptedStyleSheets = [sheet];
              shadow.append(document.createElement('span'));
              const mount = () => {
                if (!document.body || host.isConnected) return;
                document.documentElement.append(host);
                observer.disconnect();
                // A single observer on the root survives body replacement without watching page content.
                observer.observe(document.documentElement, {childList: true});
              };
              const observer = new MutationObserver(mount);
              document[key] = () => { observer.disconnect(); host.remove(); delete document[key]; };
              observer.observe(document, {childList: true, subtree: true});
              mount();
            })()
            """;
    private static final String REMOVE = "document[Symbol.for('mateclaw.browserActivityFrame')]?.()";

    private final BrowserContext context;
    private AutoCloseable initScript;

    public BrowserActivityFrame(BrowserContext context) {
        this.context = context;
    }

    public byte[] screenshot(Page page, Page.ScreenshotOptions options) {
        if (initScript == null) return page.screenshot(options);
        // A site's CSP may block Playwright's temporary screenshot stylesheet.
        // Remove the frame and its navigation hook before capture, including for saved files.
        setActive(false);
        try {
            return page.screenshot(options);
        } finally {
            setActive(true);
        }
    }

    public void setActive(boolean active) {
        if (active == (initScript != null)) return;
        try {
            if (active) {
                initScript = context.addInitScript(INSTALL);
            } else {
                initScript.close();
                initScript = null;
            }
            for (Page page : context.pages()) {
                try {
                    page.evaluate(active ? INSTALL : REMOVE);
                } catch (PlaywrightException e) {
                    // A tab may navigate or close while updating its current document.
                    log.debug("Browser activity frame skipped a changing page", e);
                }
            }
        } catch (Exception e) {
            log.debug("Browser activity frame could not be updated", e);
        }
    }
}
