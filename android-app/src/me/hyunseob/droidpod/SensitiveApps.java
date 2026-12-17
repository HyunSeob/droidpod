package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The apps Sensitive App Guard keeps remote clients out of: their screens are
 * not read, captured or touched, they are not launched, and their
 * notifications are neither listed nor answered.
 *
 * <p>An entry is a full package name, or a prefix ending in {@code .*} that
 * covers the package of that name and everything below it. Only the phone owner's saved rules apply.
 */
final class SensitiveApps {
    private static final Pattern ENTRY =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*(\\.[A-Za-z][A-Za-z0-9_]*|\\.\\*)");
    private static final int MAX_ENTRY = 255;
    /** Marks a package the owner took off the list, in the saved text. */
    private static final char ALLOWED = '!';

    private static volatile SensitiveApps last =
            new SensitiveApps("", new LinkedHashSet<>(), new LinkedHashSet<>());

    /** The text this was read from. */
    final String saved;
    /** What the owner added: package names and prefixes. */
    private final Set<String> added;
    private final List<String> addedPrefixes = new ArrayList<>();
    /** What the owner took off the list. Full names only: an exception is never wider than the app it was made for. */
    private final Set<String> allowed;

    private SensitiveApps(String saved, Set<String> added, Set<String> allowed) {
        this.saved = saved;
        this.added = added;
        this.allowed = allowed;
        for (String entry : added) {
            if (isPrefix(entry)) addedPrefixes.add(entry);
        }
    }

    /**
     * Comma-separated packages and prefixes, with ! for exact exceptions.
     * Ignore obsolete exceptions left over from older versions.
     */
    static SensitiveApps of(String saved) {
        SensitiveApps known = last;
        if (known.saved.equals(saved)) return known;
        SensitiveApps list = parse(saved, null);
        last = list;
        return list;
    }

    /** Materialize the previous defaults once, respecting both exact and prefix opt-outs. */
    static String migrate(String saved, Collection<String> previous) {
        SensitiveApps list = parse(saved, previous);
        return with(list.added, list.allowed).saved;
    }

    private static SensitiveApps parse(String saved, Collection<String> previous) {
        Set<String> added = new LinkedHashSet<>();
        Set<String> allowed = new LinkedHashSet<>();
        for (String piece : saved.split("[,\\s]+")) {
            boolean off = !piece.isEmpty() && piece.charAt(0) == ALLOWED;
            String entry = off ? piece.substring(1) : piece;
            if (!isEntry(entry) || (off && isPrefix(entry))) continue;
            (off ? allowed : added).add(entry);
        }
        if (previous != null) {
            for (String entry : previous) {
                if (!allowed.contains(entry)) added.add(entry);
            }
        }
        SensitiveApps list = new SensitiveApps(saved, added, allowed);
        allowed.removeIf(pkg -> !list.coveredByPrefix(pkg));
        return list;
    }

    /** Whether text is a package name with at least two parts, or a prefix ending in ".*". */
    static boolean isEntry(String text) {
        return text.length() <= MAX_ENTRY && ENTRY.matcher(text).matches();
    }

    static boolean isPrefix(String entry) {
        return entry.endsWith(".*");
    }

    /** Whether one entry covers pkg. Matching is exact: "com.venmo" does not cover "com.venmoney". */
    static boolean entryCovers(String entry, String pkg) {
        if (!isPrefix(entry)) return entry.equals(pkg);
        int stem = entry.length() - 2;
        return pkg.startsWith(entry.substring(0, stem)) && (pkg.length() == stem || pkg.charAt(stem) == '.');
    }

    private static boolean anyCovers(Collection<String> entries, String pkg) {
        for (String entry : entries) {
            if (entryCovers(entry, pkg)) return true;
        }
        return false;
    }

    /** Whether pkg is protected. An app the owner added by name stays protected whatever else is saved. */
    boolean covers(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return added.contains(pkg) || (!allowed.contains(pkg) && coveredByPrefix(pkg));
    }

    private boolean coveredByPrefix(String pkg) {
        return anyCovers(addedPrefixes, pkg);
    }

    /** Whether a switch for entry is on: the package is protected, or the owner added the prefix. */
    boolean has(String entry) {
        return isPrefix(entry) ? added.contains(entry) : covers(entry);
    }

    /** This list with entry, and everything it covers, protected. */
    SensitiveApps protect(String entry) {
        Set<String> more = new LinkedHashSet<>(added);
        Set<String> less = new LinkedHashSet<>(allowed);
        less.removeIf(pkg -> entryCovers(entry, pkg));
        if (isPrefix(entry) || !coveredByPrefix(entry)) more.add(entry);
        return with(more, less);
    }

    /**
     * This list without entry. A package that something else still covers
     * becomes an exception; an exception nothing covers any more is dropped,
     * so that it cannot hold back an entry added later.
     */
    SensitiveApps unprotect(String entry) {
        Set<String> more = new LinkedHashSet<>(added);
        Set<String> less = new LinkedHashSet<>(allowed);
        more.remove(entry);
        if (!isPrefix(entry)) less.add(entry);
        less.removeIf(pkg -> !anyCovers(more, pkg));
        return with(more, less);
    }

    private static SensitiveApps with(Set<String> added, Set<String> allowed) {
        StringBuilder text = new StringBuilder();
        for (String entry : added) text.append(text.length() > 0 ? ", " : "").append(entry);
        for (String pkg : allowed) text.append(text.length() > 0 ? ", " : "").append(ALLOWED).append(pkg);
        return new SensitiveApps(text.toString(), new LinkedHashSet<>(added), new LinkedHashSet<>(allowed));
    }

    /** The entries the owner added. */
    Set<String> added() {
        return new LinkedHashSet<>(added);
    }

    /** The packages the owner took off the list. */
    Set<String> allowed() {
        return new LinkedHashSet<>(allowed);
    }
}
