# Serve DroidPod through a Headscale peer

Use this build if you already operate Headscale and a trusted HTTPS reverse proxy.
The Android phone runs the MCP server, issues OAuth tokens and handles pairing,
pause and revocation. You can disconnect USB and shut down the build machine.
The phone, Headscale network and proxy must remain available.

```text
MCP client → https://mcp.example.org → HTTPS edge → tunnel connector
                                                       │
                                  encrypted tailnet    │ TCP 8080
                                                       ▼
                                     Android phone running DroidPod
```

**Trust boundary.** Unlike the standard APK, this setup terminates public TLS
at the edge. The edge and connector can read phone data, credentials and approval
pages. Use a dedicated hostname. Disable caching and request body, query string
and authorization header logging along the entire route. A public hostname lets
anyone reach the OAuth endpoints. Only pair clients you trust.

## Build and enroll

1. Join the connector to your Headscale network. Record its stable tailnet IPv4
   address. Limit access to the phone's TCP port 8080 to that peer in your network
   policy. Review the policy again before reassigning either address.
2. Follow the [build instructions](development.md#build-from-source) for the
   native binary. Run the APK build from the repository root with all three
   variables set. Replace the example values with your own.

   ```sh
   TS_CONTROL_URL=https://control.example.org \
   TS_PUBLIC_ORIGIN=https://mcp.example.org \
   TS_PROXY_IP=100.64.0.7 \
     ./android-app/build.sh
   ```

   The URLs must be distinct lowercase HTTPS DNS origins without a port, path or
   trailing slash. The IP belongs to the **connector**, in `100.64.0.0/10`. These
   three public configuration values are embedded in the APK. Keep enrollment
   keys, tunnel credentials and signing keys out of them. An incomplete profile
   fails the build. Unset all three to build the standard APK. Origin builds
   opt out of tsnet diagnostic uploads to keep Headscale registration links private.
3. Install your signed build on the spare phone. Verify the control server in
   Settings, then sign in and approve the phone through Headscale. The app
   accepts only registration links under `/register/` at that control origin.
   It ignores pre-auth keys. Grant the [Android permissions](setup.md#3-grant-the-permissions)
   needed for your tasks. Record the phone's tailnet IPv4 address in Headscale.
4. Wait for **Private MCP listener ready**. This confirms the local listener
   only. There is no Funnel, public certificate request or LAN listener on the
   phone. The app accepts connections only from the configured tailnet peer.

## Verify privately, then configure the proxy

Before publishing anything, check from the connector. In this example the
**phone** is `100.64.0.8`.

```sh
curl -fsS -H 'Host: mcp.example.org' http://100.64.0.8:8080/.well-known/oauth-authorization-server
curl -i -H 'Host: mcp.example.org' http://100.64.0.8:8080/mcp
```

Expect an issuer of `https://mcp.example.org` and a 401 challenge pointing to
that origin's protected-resource metadata. A different Host should get 421.
An unapproved peer should receive no HTTP response. The HTTP hop must stay
inside the encrypted tailnet. Do not forward Android's loopback ports.

For a [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/),
run `cloudflared` on the pinned peer. Add a dedicated hostname route only after
reviewing its exposure. This is an example rule for a locally managed tunnel,
placed before its final catch-all rule.

```yaml
- hostname: mcp.example.org
  service: http://100.64.0.8:8080
  originRequest:
    httpHostHeader: mcp.example.org
```

Require HTTPS at the edge. Forward the whole hostname, including discovery,
consent, device authorization, callbacks and streaming requests. Preserve
`Authorization` and the public Host. The server ignores forwarded host metadata.
Check whether the MCP client supports any additional interactive access gate
before relying on it.

Repeat the two checks at the public HTTPS origin from outside the tailnet.
Then [pair a client](setup.md#quick-start) with `https://mcp.example.org/mcp`,
verify `phone_status`, and test pause and revoke. A successful anonymous
`/health` request alone does not verify pairing or Android access.

## Changing or retiring a profile

Each combination of the three values has separate node state, pairing code,
webhook settings and OAuth clients. Pause and sensitive app protections persist
across profiles. Switching builds does not erase the previous profile. Revoke
clients in the active profile before switching, remove its tunnel route and
retire its Headscale node when finished. Reinstalling a build with the same
profile and signing key can reuse its saved state.
