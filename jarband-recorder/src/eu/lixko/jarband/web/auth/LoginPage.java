package eu.lixko.jarband.web.auth;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;

/**
 * The only page an anonymous visitor gets. It is self-contained, so it reveals nothing about
 * the app or its channels. A sign-in link carries the key after {@code #key=}: the fragment
 * never reaches the server or the proxy's logs, and the page clears it from the address bar.
 */
final class LoginPage {
    private static final String HTML = """
            <!doctype html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="referrer" content="no-referrer">
            <title>Jarband sign-in</title>
            <style>
              :root { color-scheme: light dark; --bg: #f6f7f9; --fg: #1b1f24; --muted: #5d6570;
                      --card: #fff; --line: #d5d9de; --accent: #2563eb; --bad: #b42318; }
              @media (prefers-color-scheme: dark) {
                :root { --bg: #111418; --fg: #e6e9ed; --muted: #9aa3ad; --card: #1a1e24;
                        --line: #2e343c; --accent: #6b9bff; --bad: #ff8a80; }
              }
              * { box-sizing: border-box; }
              body { margin: 0; min-height: 100vh; display: grid; place-items: center; padding: 16px;
                     background: var(--bg); color: var(--fg);
                     font: 15px/1.4 system-ui, -apple-system, "Segoe UI", sans-serif; }
              form { width: 100%; max-width: 360px; background: var(--card); border: 1px solid var(--line);
                     border-radius: 10px; padding: 24px; display: grid; gap: 12px; }
              h1 { font-size: 18px; margin: 0; }
              label { color: var(--muted); font-size: 13px; }
              input { width: 100%; padding: 9px 10px; border: 1px solid var(--line); border-radius: 6px;
                      background: transparent; color: inherit; font: 14px ui-monospace, monospace; }
              button { padding: 9px; border: 0; border-radius: 6px; background: var(--accent); color: #fff;
                       font: inherit; font-weight: 600; cursor: pointer; }
              button:disabled { opacity: .6; cursor: default; }
              #error { color: var(--bad); font-size: 13px; min-height: 1.2em; margin: 0; }
            </style>
            </head>
            <body>
            <form id="form">
              <h1>Jarband</h1>
              <label for="key">Access key</label>
              <input id="key" name="key" type="password" autocomplete="current-password" required autofocus>
              <button id="submit" type="submit">Sign in</button>
              <p id="error" role="alert"></p>
            </form>
            <script>
            const form = document.getElementById('form');
            const input = document.getElementById('key');
            const button = document.getElementById('submit');
            const error = document.getElementById('error');

            function nextPath() {
              const next = new URLSearchParams(location.search).get('next') || '';
              return next.startsWith('/airband') && !next.startsWith('//') && !next.includes('\\\\')
                ? next : '/airband/';
            }

            async function signIn(key) {
              button.disabled = true;
              error.textContent = '';
              try {
                const response = await fetch('/airband/login', {
                  method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: key.trim()
                });
                if (response.ok) {
                  location.replace(nextPath());
                  return;
                }
                error.textContent = response.status === 401 ? 'This key is not valid.' : 'Sign-in failed.';
              } catch {
                error.textContent = 'The server could not be reached.';
              }
              button.disabled = false;
            }

            form.addEventListener('submit', event => {
              event.preventDefault();
              signIn(input.value);
            });

            const hash = new URLSearchParams(location.hash.slice(1));
            if (hash.has('key')) {
              const key = hash.get('key');
              history.replaceState(null, '', location.pathname + location.search);
              input.value = key;
              signIn(key);
            }
            </script>
            </body>
            </html>
            """;

    private LoginPage() {
    }

    static void send(HttpServerExchange exchange) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=utf-8");
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-store");
        exchange.getResponseHeaders().put(Headers.X_FRAME_OPTIONS, "DENY");
        exchange.getResponseSender().send(HTML);
    }
}
