/** Host-side tests for the optional origin build. Prints the test profile for javac. */
final class GenerateProfileTest {
    private static final String CONTROL = "https://control.example.org";
    private static final String PUBLIC = "https://mcp.example.org";
    private static final String PROXY = "100.64.0.7";

    private static void reject(String control, String base, String peer) throws Exception {
        try {
            GenerateProfile.generate(control, base, peer);
            throw new AssertionError("Invalid or partial profile accepted");
        } catch (IllegalArgumentException expected) {
            // No fall back to a stock Funnel build.
        }
    }

    public static void main(String[] args) throws Exception {
        String stock = GenerateProfile.generate(null, null, null);
        assert stock.contains("ORIGIN = false") && stock.contains("SUFFIX = \"\"");
        reject(CONTROL, CONTROL, PROXY);
        reject("", "", "");
        for (String url : new String[]{null, "", "http://a.b", "https://a.b/", "https://a.b:443",
                "https://user@a.b", "https://a.b/path", "https://a.b?q", "https://a.b#frag",
                "https://A.b", "https://a..b", "https://127.0.0.1", "https://a.b\n", "https://a.b\";"}) {
            reject(url, PUBLIC, PROXY);
            reject(CONTROL, url, PROXY);
        }
        for (String ip : new String[]{null, "", "100.63.0.1", "100.128.0.1", "100.64.0.256",
                "100.100.100.100", "100.64.00.7", "127.0.0.1", "::1", "100.64.0.7/32"}) {
            reject(CONTROL, PUBLIC, ip);
        }
        String profile = GenerateProfile.generate(CONTROL, PUBLIC, PROXY);
        String state = profile.substring(profile.indexOf("SUFFIX"));
        assert !GenerateProfile.generate("https://other.example.org", PUBLIC, PROXY).contains(state);
        assert !GenerateProfile.generate(CONTROL, "https://other.example.org", PROXY).contains(state);
        assert !GenerateProfile.generate(CONTROL, PUBLIC, "100.127.255.255").contains(state);
        System.out.print(profile);
    }
}
