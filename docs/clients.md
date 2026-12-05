# Client foundations

The repository now contains three bounded client shells that use the gateway contract:

- `clients/web-dashboard` is an Angular standalone application with the shared Home/Plan/Calendar/
  Money/Vault/Assistant/Sessions/Settings information architecture, responsive navigation, visible
  focus, reduced-motion and dark-mode behavior, bounded Analytics reads, and explicit loading,
  partial, empty, unavailable, and retry states. It does not store bearer credentials.
- `clients/desktop-client` is a JavaFX application module with the same destination terminology,
  keyboard-selectable native rail, accessible status text, password registration and sign-in,
  OS-backed session restoration, and bounded authenticated requests over HTTPS. See
  [desktop setup](../CONTRIBUTING.md#requirements) and [ADR-052](adr/ADR-052-desktop-session-coordination.md).
- `clients/mobile` is a Flutter shell with shared Home/Plan/Calendar/Money/Vault/Assistant/
  Sessions/Settings navigation, a platform-secure password authentication boundary, native bottom
  navigation, dynamic text-friendly cards, bounded bearer-authenticated HTTP reads, refresh/retry
  states, and widget coverage. Flutter SDK/CI is an external prerequisite on hosts where it is not installed.
  The gateway origin is supplied with `--dart-define=LIFEOS_API_BASE_URL=...` (use the host-loopback
  address appropriate to the target emulator/device); the keystore is cleared on sign-out.

Run `./gradlew :clients:desktop-client:test` for the desktop JVM checks. Offline caching, push
notifications, desktop and mobile passkey UI, and the full task, calendar, and media workflows
remain follow-up work.

## Local HTTPS gateway

For local desktop development, start your development stack with the API gateway
listening on `127.0.0.1:8080`. Use [Caddy](https://caddyserver.com/docs/quick-starts/reverse-proxy)
to provide HTTPS at a loopback address. Run these commands from the repository
root in one terminal:

```bash
desktop_tls="$PWD/.gradle/desktop-tls"
mkdir -p "$desktop_tls"
chmod 700 "$desktop_tls"
cat > "$desktop_tls/Caddyfile" <<'EOF'
{
    admin off
    auto_https disable_redirects
    skip_install_trust
}
https://127.0.0.1:8443 {
    bind 127.0.0.1
    tls internal
    reverse_proxy 127.0.0.1:8080
}
EOF
XDG_DATA_HOME="$desktop_tls/data" XDG_CONFIG_HOME="$desktop_tls/config" \
    caddy run --config "$desktop_tls/Caddyfile" --adapter caddyfile
```

After Caddy starts, copy the Java 25 trust store and import the local CA into
the copy. These commands assume `JAVA_HOME` points to a JDK with the standard
`cacerts` password. From the repository root in a second terminal:

```bash
desktop_tls="$PWD/.gradle/desktop-tls"
cp "$JAVA_HOME/lib/security/cacerts" "$desktop_tls/cacerts"
"$JAVA_HOME/bin/keytool" -importcert -noprompt -alias lifeos-local -storepass changeit \
    -keystore "$desktop_tls/cacerts" -file "$desktop_tls/data/caddy/pki/authorities/local/root.crt"
JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=\"$desktop_tls/cacerts\" -Djavax.net.ssl.trustStorePassword=changeit" \
    LIFEOS_API_BASE_URL=https://127.0.0.1:8443 ./gradlew :clients:desktop-client:run
```

Use the same hostname or IP address in the origin and gateway certificate.
Close the desktop window and stop Caddy in its terminal when finished.
