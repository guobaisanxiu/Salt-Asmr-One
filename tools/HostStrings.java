import java.io.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Dev-only host inspector: dumps printable strings from entries of the Salt Player host archive.
 *
 * <pre>
 * javac -d tools/build tools/HostStrings.java
 * java -cp tools/build HostStrings &lt;host-archive&gt; [entryRegex] [stringRegex]
 * java -cp tools/build HostStrings &lt;host-archive&gt; --both &lt;markerA&gt; &lt;markerB&gt;
 * </pre>
 *
 * <p>{@code --both} prints every string of each entry that contains both markers; useful for
 * locating loader code that joins several directory-name constants.</p>
 */
public final class HostStrings {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: HostStrings <host-archive> [entryRegex] [stringRegex]");
            System.err.println("       HostStrings <host-archive> --both <markerA> <markerB>");
            System.exit(2);
        }
        String entryFilter = args.length > 1 && !args[1].equals("--both") ? args[1] : ".*";
        java.util.regex.Pattern entryPattern = java.util.regex.Pattern.compile(entryFilter);
        boolean both = args.length > 1 && args[1].equals("--both");
        String markerA = both ? args[2] : null;
        String markerB = both ? args[3] : null;
        java.util.regex.Pattern stringPattern = both ? null : java.util.regex.Pattern.compile(args.length > 2 ? args[2] : ".");
        LinkedHashSet<String> all = new LinkedHashSet<>();
        int entries = 0;
        try (ZipFile zip = new ZipFile(args[0])) {
            Enumeration<? extends ZipEntry> e = zip.entries();
            while (e.hasMoreElements()) {
                ZipEntry entry = e.nextElement();
                if (entry.isDirectory() || !entryPattern.matcher(entry.getName()).find()) continue;
                if (entry.getSize() > 32L * 1024 * 1024) continue;
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                } catch (IOException failure) {
                    continue;
                }
                entries++;
                List<String> found = strings(bytes);
                if (both) {
                    boolean hasA = false, hasB = false;
                    for (String s : found) {
                        if (s.contains(markerA)) hasA = true;
                        if (s.contains(markerB)) hasB = true;
                    }
                    if (!hasA || !hasB) continue;
                    System.out.println("##### " + entry.getName());
                    for (String s : new TreeSet<>(found)) System.out.println("    " + s);
                    continue;
                }
                for (String s : found) {
                    if (stringPattern.matcher(s).find()) all.add(entry.getName() + "\t" + s);
                }
            }
        }
        System.err.println("scanned " + entries + " entries, " + all.size() + " matches");
        for (String line : all) System.out.println(line);
    }

    /** Extracts runs of printable ASCII (4+ chars) from raw bytes; constant-pool strings are modified UTF-8. */
    private static List<String> strings(byte[] bytes) {
        List<String> out = new ArrayList<>();
        StringBuilder run = new StringBuilder();
        for (byte b : bytes) {
            int c = b & 0xff;
            if (c >= 0x20 && c <= 0x7e) {
                run.append((char) c);
            } else {
                if (run.length() >= 4) out.add(run.toString());
                run.setLength(0);
            }
        }
        if (run.length() >= 4) out.add(run.toString());
        return out;
    }
}
