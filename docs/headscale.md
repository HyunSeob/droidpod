[DroidPod](../README.md) / [Setup](setup.md)

# Use Headscale and a self-hosted Funnel (experimental)

Use a build that has **Control server** in **Settings → Network**. Earlier APKs
without this option cannot select a Headscale server. DroidPod uses Tailscale by default. If you run Headscale or have an invitation to a
compatible server, you can use the same APK. Ask the operator for the **control server**
address and whether they offer **Public Funnel**. The phone runs HTTPS, OAuth and MCP.
The operator supplies the network and, for internet clients, a public relay.

## Connect the phone

1. During setup or in **Settings → Network**, tap **Choose** beside
   **Control server** and choose **Headscale**.
2. Enter a trusted HTTPS address such as `https://control.example.org`. Use a
   lowercase DNS name without a port, path or trailing slash. Tap **Review**,
   check the address, then tap **Switch**. DroidPod restarts the connection.
3. Tap **Sign In**. DroidPod opens a registration link under `/register/` on that
   server. Complete registration with the operator and wait for the phone to obtain
   its HTTPS certificate.
4. Each new Headscale server starts in **Tailnet Only**. Copy the exact **MCP URL**
   from DroidPod, including any hostname suffix. The web setup page builds
   `.ts.net` addresses, so use the URL from the phone directly in your MCP client.
5. For a client outside your tailnet, have the operator configure the relay and
   public DNS first. Switch **Settings → Network** to **Public Funnel**. Anyone
   with the URL can reach the endpoint. MCP access still requires OAuth.

Follow [client setup](setup.md#5-connect-a-client) to pair. Enter the six-digit code
only on the consent page at the same HTTPS host as the phone's MCP URL. Never send
it to an agent. Choosing **Tailnet Only** again stops the phone accepting Funnel
connections. Ask the operator to remove any unused public DNS or proxy routes.

## Operator checklist

- **Both modes.** Serve Headscale over trusted HTTPS. A [proxy in front of
  Headscale](https://headscale.net/stable/ref/integration/reverse-proxy/) must
  support the Tailscale control protocol. Enable MagicDNS and
  [node certificates](https://github.com/c4software/headscale/blob/funnel/docs/ref/dns.md)
  with DNS-01 in a public zone you control. Check that the phone receives its own
  MagicDNS name in `CertDomains`. Issuing a public certificate discloses this name
  in Certificate Transparency logs.
- **Public Funnel.** Use a server and relay that implement the
  [experimental Funnel protocol](https://github.com/c4software/headscale/blob/funnel/docs/ref/funnel.md).
  Enabling node certificates alone won't publish a service. Enable Funnel on TCP
  443, grant the phone the `funnel` attribute, and assign the relay tag only to the
  intended `funneld` node. Point the phone's public DNS name (for example,
  `droidpod.net.example.org`) at the relay. Inside the tailnet, MagicDNS still
  resolves that name to the phone.
- **Routing.** The relay can accept public TCP 443 directly and forward the TLS
  stream to the phone. If you add a proxy, preserve the phone's hostname for
  TLS SNI and HTTP Host. A proxy that terminates TLS can read tokens and phone
  data. Use a trusted proxy, verify the upstream certificate and disable caching
  and logging of sensitive requests.
- **Roaming.** A public relay lets an outside client reach a phone on home Wi-Fi.
  For the phone itself to work away from home, make sure it can also resolve and
  reach the control server from those networks. Check STUN for NAT traversal and
  [DERP connectivity](https://headscale.net/stable/ref/derp/) for networks where
  the phone and relay cannot connect directly.

## Verify the route

**LIVE** indicates that the listener is running. Test the public route separately
from a device outside the tailnet, using the hostname shown on the phone.

```sh
origin=https://droidpod.net.example.org
curl -fsS "$origin/.well-known/oauth-authorization-server"
curl -i -H 'Content-Type: application/json' -d '{}' "$origin/mcp"
```

Check that the issuer matches the origin and the second request returns **401**
with a Bearer challenge. Pair a client with read-only access and call `phone_status`.
If you need the phone to roam, repeat the test after moving it to mobile data.
In **Tailnet Only**, the public route must no longer deliver requests to DroidPod.

## Changing servers

To return to Tailscale, choose **Tailscale** under **Control server** and confirm
the switch. Each server has its own node identity, certificate state, pairing
code, clients, webhook settings and network mode. Returning to a previous server
can restore access for its paired clients. Revoke clients before leaving a server
permanently. Pause and Sensitive App Guard apply across servers.
