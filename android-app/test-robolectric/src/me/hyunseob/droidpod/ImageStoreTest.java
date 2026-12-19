package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowSystemClock;

/** The in-memory file_id store: token shape, binding, TTL and cache limits. */
@RunWith(RobolectricTestRunner.class)
public class ImageStoreTest {
    private ImageStore store;

    @Before
    public void setUp() {
        TestApp.reset();
        store = new ImageStore();
    }

    private static byte[] jpeg(int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte) (i * 31 + 7);
        return b;
    }

    @Test
    public void fileIdIsARandom192BitToken() {
        String a = store.put("c1", jpeg(64), 1000L);
        String b = store.put("c1", jpeg(64), 1000L);
        assertNotNull(a);
        assertNotNull(b);
        assertNotEquals(a, b);
        assertTrue(a, a.startsWith("file_"));
        // 24 random bytes, base64url without padding: 32 characters, and nothing but the prefix.
        assertTrue("token is too short for 128+ random bits: " + a,
                a.substring("file_".length()).matches("[A-Za-z0-9_-]{32}"));
        assertFalse(a.contains("1000"));
    }

    @Test
    public void handleIsBoundToTheClientItWasIssuedTo() {
        String id = store.put("client-a", jpeg(32), 1000L);
        ImageStore.Lookup mine = store.find("client-a", id);
        assertNotNull(mine.entry);
        ImageStore.Lookup other = store.find("client-b", id);
        assertNull(other.entry);
        assertEquals("other_client", other.reason);
        ImageStore.Lookup unknown = store.find("client-a", "file_doesnotexist");
        assertNull(unknown.entry);
        assertEquals("unknown", unknown.reason);
        assertNull(store.find(null, id).entry);
    }

    @Test
    public void ttlIsFiveMinutesOnTheMonotonicClock() {
        String id = store.put("c1", jpeg(32), 1000L);
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5).minusMillis(1));
        assertNotNull("still valid just before 5 minutes", store.find("c1", id).entry);

        ShadowSystemClock.advanceBy(Duration.ofMillis(1));
        ImageStore.Lookup expired = store.find("c1", id);
        assertNull(expired.entry);
        assertEquals("expired", expired.reason);
        assertEquals(0, store.size());
        assertEquals(0L, store.bytes());
    }

    @Test
    public void anExpiredEntryIsEvictedBeforeTheLimitsAreChecked() {
        for (int i = 0; i < ImageStore.MAX_ENTRIES_PER_CLIENT; i++) {
            assertNotNull(store.put("c1", jpeg(16), 1000L + i));
        }
        assertEquals(ImageStore.MAX_ENTRIES_PER_CLIENT, store.size());
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5));
        String fresh = store.put("c1", jpeg(16), 2000L);
        assertNotNull(fresh);
        assertEquals(1, store.size());
    }

    @Test
    public void perClientEntryLimitEvictsTheLeastRecentlyUsed() {
        String[] ids = new String[ImageStore.MAX_ENTRIES_PER_CLIENT];
        for (int i = 0; i < ids.length; i++) ids[i] = store.put("c1", jpeg(32), 1000L + i);
        // Touch the oldest, so the second oldest becomes the least recently used.
        assertNotNull(store.find("c1", ids[0]).entry);
        String extra = store.put("c1", jpeg(32), 2000L);
        assertNotNull(extra);
        assertEquals(ImageStore.MAX_ENTRIES_PER_CLIENT, store.size());
        assertNotNull("the touched entry stays", store.find("c1", ids[0]).entry);
        assertNull("the least recently used entry was evicted", store.find("c1", ids[1]).entry);
        assertNotNull(store.find("c1", extra).entry);
    }

    @Test
    public void perClientByteLimitEvictsOldJpegs() {
        int quarter = (int) (ImageStore.MAX_BYTES_PER_CLIENT / 4); // 2 MB
        String a = store.put("c1", jpeg(quarter), 1L);
        String b = store.put("c1", jpeg(quarter), 2L);
        String c = store.put("c1", jpeg(quarter), 3L);
        String d = store.put("c1", jpeg(quarter), 4L);
        assertNotNull(a);
        assertEquals(ImageStore.MAX_BYTES_PER_CLIENT, store.bytes());
        // One more byte goes over 8 MB: the oldest goes first.
        String e = store.put("c1", jpeg(1), 5L);
        assertNotNull(e);
        assertTrue(store.bytes() <= ImageStore.MAX_BYTES_PER_CLIENT);
        assertNull(store.find("c1", a).entry);
        assertNotNull(store.find("c1", b).entry);
        assertNotNull(store.find("c1", d).entry);
        assertNotNull(store.find("c1", e).entry);
    }

    @Test
    public void anEntryLargerThanTheClientLimitIsNotStored() {
        assertNull(store.put("c1", jpeg((int) ImageStore.MAX_BYTES_PER_CLIENT + 1), 1L));
        assertEquals(0, store.size());
        assertEquals(0L, store.bytes());
    }

    @Test
    public void totalLimitEvictsAcrossClients() {
        String[] first = new String[4];
        for (int i = 0; i < 4; i++) {
            first[i] = store.put("client-" + i, jpeg((int) ImageStore.MAX_BYTES_PER_CLIENT), 1L + i);
            assertNotNull(first[i]);
        }
        assertEquals(ImageStore.MAX_BYTES_TOTAL, store.bytes());
        String extra = store.put("client-4", jpeg(1024), 9L);
        assertNotNull(extra);
        assertTrue(store.bytes() <= ImageStore.MAX_BYTES_TOTAL);
        assertNull("the oldest entry across clients was evicted", store.find("client-0", first[0]).entry);
        assertNotNull(store.find("client-1", first[1]).entry);
        assertNotNull(store.find("client-4", extra).entry);
    }

    @Test
    public void clearDropsEveryHandleAndCopyResult() {
        String id = store.put("c1", jpeg(32), 1L);
        assertNotNull(id);
        store.clear();
        assertEquals(0, store.size());
        assertEquals(0L, store.bytes());
        assertEquals("unknown", store.find("c1", id).reason);
    }

    @Test
    public void logsNeverCarryTheToken() {
        String id = store.put("c1", jpeg(32), 1L);
        String masked = ImageStore.mask(id);
        assertEquals("file_…", masked);
        assertFalse(masked.contains(id.substring(5, 12)));
        assertEquals("(null)", ImageStore.mask(null));
        assertEquals("(empty)", ImageStore.mask(""));
        assertEquals("…", ImageStore.mask("some-secret-value"));
    }
}
