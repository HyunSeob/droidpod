package me.hyunseob.droidpod;

final class VideoRecoveryTest {
    static void run() {
        Object consent = new Object();
        VideoRecovery r = new VideoRecovery();
        Check.that(!r.available(null), "no video without consent");
        Check.that(r.available(consent), "first viewer");
        r.beginClose();
        Check.that(r.closing(), "reconnect waits for asynchronous codec release");
        r.endClose();
        Check.that(!r.closing(), "reconnect can now start");
        Check.that(r.failed(consent, true), "one transient failure is retryable");
        Check.that(r.available(consent), "retains current consent for recovery");
        Check.that(!r.failed(consent, true), "repeated failure falls back");
        Check.that(!r.available(consent), "no unlimited encoder restarts");
        Check.that(!r.failed(consent, true), "terminal failure stays terminal");
        r.beginClose();
        r.clearConsent();
        Check.that(!r.available(null), "revocation does not grant consent");
        Object newConsent = new Object();
        Check.that(r.available(newConsent), "new consent allows video");
        Check.that(r.closing(), "new consent still waits for previous codec");
        r.endClose();
        Check.that(!r.closing(), "release finished");
        Check.that(!r.failed(newConsent, false), "non-retryable failure stops immediately");
        Check.that(!r.available(newConsent), "broken mirror never retried");
    }
}
