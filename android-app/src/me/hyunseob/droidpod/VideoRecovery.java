package me.hyunseob.droidpod;

/** Bounded encoder recovery within an existing screen-sharing consent.
 *
 * <p>The owner must still grant the projection. A transient codec failure may
 * be retried once on its existing mirror; another failure needs new consent.
 * A new encoder must wait until the previous codec has released its resources.
 * Called under OwnerVideo's lock, so neither the close callback nor a new
 * viewer can start an overlapping codec.
 */
final class VideoRecovery {
    private Object retried;
    private Object failed;
    private int closing;

    boolean available(Object projection) {
        return projection != null && projection != failed;
    }

    boolean failed(Object projection, boolean retryable) {
        if (projection == null || projection == failed) return false;
        if (retryable && projection != retried) {
            retried = projection;
            return true;
        }
        failed = projection;
        return false;
    }

    void clearConsent() {
        retried = failed = null;
        // A previous codec may still be releasing after consent was withdrawn.
    }

    void beginClose() { closing++; }
    void endClose() { closing--; }
    boolean closing() { return closing > 0; }
}
