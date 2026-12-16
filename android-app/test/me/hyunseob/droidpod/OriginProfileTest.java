package me.hyunseob.droidpod;

/** Run against the generated origin profile, not the default build. */
final class OriginProfileTest {
    private static BridgeState event(String line) {
        return BridgeState.update(bs -> TsEvents.apply(bs, line, false, 1000L));
    }

    public static void main(String[] args) {
        assert BuildProfile.ORIGIN && !BuildProfile.SUFFIX.isEmpty();
        String control = "https://control.example.org";
        String login = control + "/register/aA2-_";
        String address = "https://mcp.example.org/mcp";
        assert SafeUrls.isLogin(login);
        for (String url : new String[]{null, "", "https://login.tailscale.com/a/abc", control + "/register/",
                control + ".evil.example/register/x", control + "@evil.example/register/x",
                control + ":443/register/x", control + "/admin", login + "/more", login + "?next=evil",
                login + "#fragment", login + "%2f", login + "\n", address}) {
            assert !SafeUrls.isLogin(url);
        }
        MainUi.Inputs in = new MainUi.Inputs();
        in.origin = true;
        in.pairingCode = "123456";
        in.st = event("TS_LOGIN_URL=" + login);
        assert login.equals(MainUi.of(in).tsRun.url);
        assert event("MCP_URL=https://other.example.org/mcp").mcpUrl.isEmpty();
        assert !event("MCP_URL=" + address).funnelReady;
        assert !event("READY Origin listening on https://untrusted.example/mcp").funnelReady;
        assert !event("READY Funnel listening on " + address).funnelReady;
        in.st = event("READY Origin listening on " + address);
        MainUi ui = MainUi.of(in);
        assert ui.live && ui.statusTitle.equals("Private MCP listener ready");
        assert ui.statusDetail.contains("External route unverified");
        assert ui.setupPrompt.contains(address);
        assert event("TS_NEEDS_LOGIN=https://elsewhere.example/register/x").authUrl.isEmpty();
        assert login.equals(event("TS_NEEDS_LOGIN=" + login).authUrl);
        System.out.println("Origin profile checks passed");
    }
}
