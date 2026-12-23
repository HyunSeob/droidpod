package me.hyunseob.droidpod.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.List;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/**
 * What the driver's own scripts find in real pages, above all which fields they
 * take for a password, a code or a card. Needs a Chrome or Chromium on this
 * machine; without one it is skipped, but never on CI.
 */
@RunWith(RobolectricTestRunner.class)
public class PageDriverChromiumTest {
    private static HeadlessChromium page;

    private final PageDriver driver;
    private final Op op = new Op() {
        @Override
        public long deadline() {
            return Long.MAX_VALUE;
        }

        @Override
        public void check() {
        }

        @Override
        public void commit() {
        }
    };

    public PageDriverChromiumTest() throws Exception {
        if (page == null) {
            File browser = HeadlessChromium.installed();
            if (browser == null && System.getenv("CI") == null) assumeTrue("No Chrome or Chromium found", false);
            assertNotNull("CI needs a Chrome or Chromium: set CHROME_BIN", browser);
            page = new HeadlessChromium(browser);
        }
        driver = new PageDriver(page, page);
    }

    @AfterClass
    public static void closeBrowser() {
        if (page != null) page.close();
        page = null;
    }

    @Before
    public void nothingLeft() throws Exception {
        page.show("<p>Nothing here</p>");
    }

    private List<Node> css(String css) throws BrowserException {
        return driver.find(new Locator(null, null, css), 50, op);
    }

    private Node one(String css) throws BrowserException {
        List<Node> found = css(css);
        assertEquals(css, 1, found.size());
        return found.get(0);
    }

    /** What reading the element gives, or the code it was refused with. */
    private String read(String css) throws BrowserException {
        try {
            return driver.readField(one(css), op);
        } catch (BrowserException e) {
            return e.code;
        }
    }

    private String seen() throws BrowserException {
        StringBuilder out = new StringBuilder();
        for (Node node : driver.snapshot(Mode.DESKTOP, 400, op).nodes()) {
            out.append(node.handle() != null ? "*" : "").append(node.role()).append(' ').append(node.name()).append('\n');
        }
        return out.toString();
    }

    private String name(String css) throws BrowserException {
        return one(css).name();
    }

    private static final String KEPT = "Kept-7316";

    private static String typed(String field) {
        return field.replace(">", " value='" + KEPT + "'>");
    }

    /** Fields as sites write them, by the ways they say what they are for. */
    @Test
    public void secretFieldsAreKnownByWhateverNamesThem() throws Exception {
        String[] secret = {
            "<input type=password>", "<input autocomplete=one-time-code>", "<input autocomplete='billing cc-csc'>",
            "<input autocomplete='section-a current-password webauthn' type=text>",
            "<input id=otp1>", "<input id=otp_2>", "<input name=otpInput>", "<input name=smsOtp>", "<input name=userotp>",
            "<input name=totp>", "<input id=ccnum>", "<input name=cc-number>", "<input name=ccNo>", "<input id=cardNumber>",
            "<input id=card_num>", "<input name=cardExpiry>", "<input name=card-exp>", "<input name=expMonth>",
            "<input name=expirationYear>", "<input id=cvv2>", "<input name=securityCode>", "<input name=cvcField>",
            "<input id=pinCode>", "<input id=userPin>", "<input name=PINCode>", "<input id=ssn>", "<input name=ssnLast4>",
            "<input name=verificationCode>", "<input id=authCode>", "<input name=loginPw>", "<input name=user_pass>",
            "<input name=passwd>", "<input name=recovery-code>", "<input name=twoFactor aria-label='2FA token'>",
            "<input placeholder='MM / YY'>", "<input placeholder='One-time code'>", "<input title='Card number'>",
            "<input aria-label='Enter your PIN'>", "<input aria-label='비밀번호'>", "<input placeholder='인증 번호 6자리'>",
            "<input placeholder='카드번호'>", "<input aria-label='请输入验证码'>", "<input aria-label='Contraseña'>",
            "<input aria-label='Código de verificación'>", "<input style='-webkit-text-security:disc'>",
            "<input aria-label='ＰＩＮ'>",
        };
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < secret.length; i++) html.append("<p class=s").append(i).append(">").append(typed(secret[i]));
        page.show(html.toString());
        for (int i = 0; i < secret.length; i++) {
            assertEquals(secret[i], "sensitive_field", read(".s" + i + " > input"));
        }
        assertFalse(seen(), seen().contains("7316"));
    }

    @Test
    public void ordinaryFieldsAreRead() throws Exception {
        String[] open = {
            "<input type=text name=q>", "<input type=email name=email>", "<input name=shippingAddress>",
            "<input name=spinner>", "<input name=opinion>", "<input name=zipCode>", "<input name=promo-code>",
            "<input name=areaCode>", "<input name=expectedDate>", "<input name=passenger>", "<input name=compass>",
            "<input name=cc aria-label=Cc>", "<input name=occasion>", "<input name=discardNote>", "<input name=orderNumber>",
            "<input name=accessory>", "<input name=experience>", "<input name=postcard>", "<input name=keypad>",
            "<input name=description placeholder='Author name'>", "<input aria-label='배송 번호'>",
            "<input aria-label='密集'>", "<input placeholder='MM/DD/YYYY'>", "<input placeholder='YYYY-MM'>",
        };
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < open.length; i++) html.append("<p class=s").append(i).append(">").append(typed(open[i]));
        page.show(html + "<p>Password rules<p><label>Show password <input id=c type=checkbox checked></label>"
                + "<label><input id=r type=radio name=pay>Credit card</label>");
        for (int i = 0; i < open.length; i++) assertEquals(open[i], KEPT, read(".s" + i + " > input"));
        assertEquals("a switch beside a password holds none", "true", read("#c"));
        assertEquals("nor does a choice", "false", read("#r"));
        assertFalse("what is typed is not in a snapshot all the same", seen().contains("7316"));
        assertFalse("and nobody is asked for a secret", driver.asksForSecret(op));
    }

    @Test
    public void labelsCountWhereverTheyAre() throws Exception {
        page.show("<span id=l1>Verification</span><span id=l2>code</span><input id=a aria-labelledby='l1 l2' value=481516>"
                + "<label for=b>Security code</label><input id=b value=481516>"
                + "<label>Card number <span><input id=c value=481516></span></label>"
                + "<div id=l3 aria-label='One-time password'></div><input id=d aria-labelledby=l3 value=481516>"
                + "<div>Enter the PIN</div><div><input id=e value=481516></div>"
                + "<label>Country <select><option>Passcode Island</select></label>"
                + "<label for=g>City</label><input id=g value=481516>"
                + "<div>Password</div><div><input id=h aria-label=Nickname value=481516></div>");
        for (String field : new String[] {"#a", "#b", "#c", "#d", "#e"}) assertEquals(field, "sensitive_field", read(field));
        assertEquals("Passcode Island", read("select"));
        assertEquals("481516", read("#g"));
        assertEquals("its own name counts, not the text before it", "481516", read("#h"));
    }

    @Test
    public void boxesForOneCharacterEachAreACode() throws Exception {
        String box = "<input maxlength=1 value=7>";
        page.show("<div id=code>" + box.repeat(6) + "</div><form><div><p><input id=initial maxlength=1 value=K></div></form>");
        assertEquals("sensitive_field", driverRead(css("#code input").get(3)));
        assertEquals("K", read("#initial"));
        assertTrue(driver.asksForSecret(op));
    }

    private String driverRead(Node node) {
        try {
            return driver.readField(node, op);
        } catch (BrowserException e) {
            return e.code;
        }
    }

    @Test
    public void editableTextIsAField() throws Exception {
        page.show("<div id=otp contenteditable role=textbox aria-label='Enter OTP'><b id=in>481516</b></div>"
                + "<p id=by>Verification code</p><div id=t contenteditable aria-labelledby=by>481516</div>"
                + "<section id=around>Hello <span contenteditable aria-label=PIN>481516</span></section>"
                + "<h1 id=h contenteditable>Draft 2342</h1>"
                + "<div id=note contenteditable aria-label=Note><a href='#x' id=link>Draft 2342</a></div>");
        for (String field : new String[] {"#otp", "#in", "#t", "#around"}) {
            assertEquals(field, "sensitive_field", read(field));
        }
        assertEquals("Draft 2342", read("#note"));
        String seen = seen();
        assertFalse(seen, seen.contains("4815"));
        assertFalse("a heading somebody types into is a field as well: " + seen, seen.contains("2342"));
        assertTrue(seen, seen.contains("*textbox Enter OTP\n"));
        assertEquals("", name("#h"));
        assertEquals("", name("#link"));
        assertTrue(driver.asksForSecret(op));
    }

    /** The same rule for everything around a field: a snapshot, a search by name and one by selector. */
    @Test
    public void nothingAroundAFieldTellsWhatItHolds() throws Exception {
        page.show("<button id=b><span>Send</span> <input aria-label=Amount value=481516></button>"
                + "<a id=a href='#x'>Reply <span contenteditable aria-label=Text>481516</span></a>"
                + "<div id=o role=option><label>Pick <textarea aria-label=Why>481516</textarea></label></div>"
                + "<h2 id=h>Pay <input aria-label=Sum value=481516></h2>"
                + "<input id=code autocomplete=one-time-code value=481516>"
                + "<button id=ref aria-labelledby='code'>Resend</button>"
                + "<button id=desc aria-label='Your code is 481 516'>Copy</button>"
                + "<button id=ok>Continue</button><h3 id=plain>Plain</h3>");
        String seen = seen();
        assertFalse(seen, seen.replace(" ", "").contains("481516"));
        for (Node node : css("button,a,[role=option],h2,h3,input,textarea,span,label,div")) {
            assertFalse(node.role() + " " + node.name(), node.name().replace(" ", "").contains("4815"));
        }
        assertEquals("Send", name("#b"));
        assertEquals("Reply", name("#a"));
        assertEquals("", name("#ref"));
        assertEquals("", name("#desc"));
        assertEquals("Continue", name("#ok"));
        assertEquals("Pay", name("#h"));
        assertEquals("Plain", name("#plain"));
        assertTrue(seen, seen.contains("*button Send\n") && seen.contains("*button Continue\n"));
        assertEquals("by name as well", 1, driver.find(new Locator("button", "Send", null), 5, op).size());
        assertEquals(0, driver.find(new Locator("button", "481516", null), 5, op).size());
    }

    /** Code fields that are drawn by the page: an invisible input on top of a box for each character. */
    @Test
    public void textThatRepeatsASecretIsOne() throws Exception {
        String slot = "<div class=slot style='width:40px;height:40px;float:left'>";
        page.show("<div id=group style='position:relative;width:240px;height:40px'>"
                + slot + "4</div>" + slot + "8</div>" + slot + "1</div>" + slot + "5</div>" + slot + "1</div>" + slot + "6</div>"
                + "<input id=code autocomplete=one-time-code value=481516 style='position:absolute;inset:0;width:240px;"
                + "height:40px;opacity:0;padding:0;border:0'></div>"
                + "<p id=copy>We got 481 516.</p><p id=other>Order 8 of 1</p>"
                + "<div style='position:relative;width:300px;height:40px'><input type=password id=pw value=hunter22 "
                + "style='width:300px;height:40px'><label for=pw id=float style='position:absolute;left:8px;top:8px'>Password</label></div>");
        assertEquals("sensitive_field", read("#group"));
        for (Node slotNode : css(".slot")) assertEquals("sensitive_field", driverRead(slotNode));
        assertEquals("sensitive_field", read("#copy"));
        assertEquals("other digits are just digits", "Order 8 of 1", read("#other"));
        assertEquals("a label on top of its field is a label", "Password", read("#float"));
        String seen = seen();
        assertFalse(seen, seen.contains("481") || seen.contains("text 4") || seen.contains("text 8 1"));
        assertTrue(seen, seen.contains("text Order 8 of 1\n"));
        assertFalse(seen, seen.contains("hunter"));
    }

    @Test
    public void shadowTreesHideNothing() throws Exception {
        page.show("<x-login id=host></x-login><p id=after>After</p>");
        page.eval("(() => { const root = document.getElementById('host').attachShadow({mode: 'open'});"
                + "root.innerHTML = '<p>Sign in</p><input id=otp1 value=481516><p>481516</p>'; })()");
        String seen = seen();
        assertFalse(seen, seen.contains("481516"));
        assertTrue(seen, seen.contains("text Sign in\n"));
        assertTrue(driver.asksForSecret(op));
    }

    @Test
    public void pagesThatAskForASecretAreNotPictured() throws Exception {
        String[] asks = {
            "<form><input type=email><input type=password></form>",
            "<div style='height:5000px'></div><input name=otp1>",
            "<input id=ccnum>", "<input name=cardExpiry>",
            "<p id=x>Enter the verification code</p><div contenteditable aria-labelledby=x>&nbsp;</div>",
            "<input autocomplete=one-time-code style='opacity:0'>",
            "<iframe srcdoc='<input type=password>' width=300 height=200></iframe>",
            "<iframe src='data:text/html,<input>' title='Secure card number input frame' width=300 height=40></iframe>",
            "<iframe src='data:text/html,<input>' name=checkout-frame width=300 height=40></iframe>",
        };
        for (String html : asks) {
            page.show(html);
            assertTrue(html, driver.asksForSecret(op));
        }
        String[] fine = {
            "<form><input name=q><select><option>Password</option></select><button>Sign in</button></form>",
            "<div style='display:none'><input type=password></div>",
            "<input type=password style='visibility:hidden'><p>Forgot your password?</p>",
            "<iframe srcdoc='<p>Password reset</p>' width=300 height=200></iframe>",
            "<iframe src='data:text/html,<p>Ad' title='Advertisement' width=300 height=200></iframe>",
            "<iframe src='data:text/html,x' title='Secure payment controller' width=0 height=0 style='border:0'></iframe>",
        };
        for (String html : fine) {
            page.show(html);
            assertFalse(html, driver.asksForSecret(op));
        }
    }

    @Test
    public void actingStillWorks() throws Exception {
        page.show("<input id=pw type=password aria-label=Password><button id=b onclick='this.textContent=pw.value'>Go</button>"
                + "<input id=q aria-label=Search>");
        driver.type(driver.find(new Locator("textbox", "Search", null), 2, op).get(0), "한글 a", op);
        assertEquals("한글 a", read("#q"));
        driver.type(one("#pw"), "hunter22", op);
        assertEquals("hunter22", page.eval("pw.value"));
        driver.click(Mode.DESKTOP, one("#b"), op);
        driver.settle(op);
        assertEquals("the click has arrived", "hunter22", page.eval("b.textContent"));
        assertEquals("sensitive_field", read("#b"));
        assertEquals("", name("#b"));
        assertFalse(seen(), seen().contains("hunter22"));
    }

    @Test
    public void aBusyPageIsWaitedFor() throws Exception {
        page.show("<p id=p>0</p>");
        page.eval("void setTimeout(() => { const until = Date.now() + 400; while (Date.now() < until); p.textContent = 'done'; })");
        driver.settle(op);
        assertEquals("done", page.eval("p.textContent"));
    }
}
