package me.hyunseob.droidpod;

/** URL validation, state isolation and presentation for both providers in one build. */
final class HeadscaleProfileTest {
    private static BridgeState event(String line) {
        return BridgeState.update(bs -> TsEvents.apply(bs, line, false, 1000L));
    }

    public static void main(String[] args) {
        NetworkProfile stock = BridgeState.get().profile;
        assert !stock.headscale && "tsnet-state".equals(stock.key("tsnet-state"));
        for (String bad : new String[]{null, "", "http://a.b", "https://a.b/", "https://a.b:443",
                "https://user@a.b", "https://a.b/path", "https://a.b?q", "https://a.b#frag",
                "https://A.b", "https://a..b", "https://127.0.0.1", "https://a.b\n"}) {
            assert !NetworkProfile.validOrigin(bad);
            if (!"".equals(bad)) assert !NetworkProfile.load(bad).usable();
        }
        String control = "https://control.example.org";
        String login = control + "/register/aA2-_";
        String address = "https://mcp.example.org/mcp";
        NetworkProfile custom = NetworkProfile.headscale(control);
        assert !SafeUrls.isLogin(login, stock);
        assert SafeUrls.isLogin(login, custom);
        assert !custom.key("state").equals(stock.key("state"));
        assert !custom.key("state").equals(NetworkProfile.headscale("https://other.example.org").key("state"));
        assert custom.key("state").equals(NetworkProfile.load(control).key("state"));
        BridgeState.selectProfile(custom);
        for (String url : new String[]{null, "", "https://login.tailscale.com/a/abc", control + "/register/",
                control + ".evil.example/register/x", control + "@evil.example/register/x",
                control + ":443/register/x", control + "/admin", login + "/more", login + "?next=evil",
                login + "#fragment", login + "%2f", login + "\n", address}) {
            assert !SafeUrls.isLogin(url, custom);
        }
        MainUi.Inputs in = new MainUi.Inputs();
        in.pairingCode = "123456";
        in.st = event("TS_LOGIN_URL=" + login);
        assert login.equals(MainUi.of(in).tsRun.url);
        assert MainUi.of(in).tsDesc.contains(control);
        assert Alerts.pick(in.st, true, true, 0L).title.contains("Headscale");
        assert event("FUNNEL_HELP_URL=https://login.tailscale.com/admin").funnelHelpUrl.isEmpty();
        assert !event("MCP_URL=" + address).funnelReady;
        in.st = event("FUNNEL_ERROR=HTTPS required");
        assert MainUi.of(in).tsRun.act == MainUi.Act.OPEN_SETTINGS;
        in.tailnetOnly = true;
        in.st = event("TAILNET_ERROR=HTTPS required");
        assert MainUi.of(in).tsRun.act == MainUi.Act.OPEN_SETTINGS;
        event("TAILNET_LISTENING");
        event("CERT_PROVISIONING=mcp.example.org");
        in.st = event("CERT_READY=mcp.example.org");
        assert !MainUi.of(in).live;
        in.st = event("READY Tailnet-only listening on " + address);
        assert MainUi.of(in).live;
        in.tailnetOnly = false;
        in.st = event("READY Funnel listening on " + address);
        assert MainUi.of(in).live && MainUi.of(in).setupPrompt.contains(address);
        in.st = BridgeState.update(bs -> {
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = 300000;
        });
        assert Alerts.pick(in.st, true, true, 0L).body.contains("Headscale");
        assert StatusIssues.collect(in.st, true, true, true, true, 0L).get(0).userAction.contains("Headscale");
        assert event("TS_NEEDS_LOGIN=https://elsewhere.example/register/x").authUrl.isEmpty();
        assert login.equals(event("TS_NEEDS_LOGIN=" + login).authUrl);
        BridgeState.selectProfile(stock);
        assert BridgeState.get().authUrl.isEmpty() && BridgeState.get().mcpUrl.isEmpty();
        assert !BridgeState.get().funnelReady;
        assert event("TS_LOGIN_URL=" + login).authUrl.isEmpty();
        System.out.println("Headscale profile checks passed");
    }
}
