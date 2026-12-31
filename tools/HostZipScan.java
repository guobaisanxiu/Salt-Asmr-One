import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Development helper: inspect the Salt Player host archive (ffmpeg-x64.dll, a zip)
 * without extracting it (the archive contains class names differing only in case,
 * which collide on a Windows filesystem).
 *
 * Usage:
 *   java HostZipScan.java <zip> list <regex>
 *   java HostZipScan.java <zip> refs <regex-of-entry-name> <utf8-string>
 *   java HostZipScan.java <zip> classes-containing <utf8-string>
 */
public final class HostZipScan {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: HostZipScan <zip> list|refs <...>");
            System.exit(2);
        }
        String zipPath = args[0];
        String command = args[1];
        if (command.equals("list")) {
            Pattern pattern = Pattern.compile(unescape(args[2]));
            try (ZipFile zip = new ZipFile(zipPath)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (pattern.matcher(name).find()) {
                        System.out.println(esc(name));
                    }
                }
            }
        } else if (command.equals("refs") || command.equals("classes-containing")) {
            Pattern pattern = command.equals("refs") ? Pattern.compile(unescape(args[2])) : Pattern.compile(".*");
            byte[] needle = unescape(command.equals("refs") ? args[3] : args[2])
                    .getBytes(StandardCharsets.UTF_8);
            try (ZipFile zip = new ZipFile(zipPath)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.endsWith(".class") || !pattern.matcher(name).find()) {
                        continue;
                    }
                    try (InputStream input = zip.getInputStream(entry)) {
                        byte[] bytes = input.readAllBytes();
                        if (contains(bytes, needle)) {
                            System.out.println(esc(name));
                        }
                    }
                }
            }
        } else if (command.equals("javap")) {
            // args: <zip> javap <flags...> <escaped-class-name>
            // Class names may contain \\uXXXX escapes so the shell never has to pass non-ASCII.
            try (ZipFile zip = new ZipFile(zipPath)) {
                String zipName = zip.getName();
                List<String> javapArgs = new ArrayList<>();
                javapArgs.add("-p");
                javapArgs.add("-c");
                javapArgs.add("-classpath");
                javapArgs.add(zipName);
                for (int i = 2; i < args.length; i++) {
                    String token = unescape(args[i]);
                    if (token.equals("-p")) {
                        // already included
                    } else if (token.startsWith("--")) {
                        // ignore unknown modifier
                    } else if (i == args.length - 1) {
                        javapArgs.add(token);
                    }
                }
                Class<?> main = Class.forName("com.sun.tools.javap.Main");
                java.lang.reflect.Method run = main.getMethod("run", String[].class, java.io.PrintWriter.class);
                java.io.PrintWriter out = new java.io.PrintWriter(System.out, true, StandardCharsets.UTF_8);
                Integer code = (Integer) run.invoke(null,
                        javapArgs.toArray(new String[0]), out);
                out.flush();
                if (code != null && code != 0) {
                    System.exit(code);
                }
            }
        } else if (command.equals("javap-plain")) {
            // args: <zip> javap-plain <escaped-class-name>  (no -c)
            try (ZipFile zip = new ZipFile(zipPath)) {
                List<String> javapArgs = new ArrayList<>();
                javapArgs.add("-p");
                javapArgs.add("-classpath");
                javapArgs.add(zip.getName());
                javapArgs.add(unescape(args[2]));
                Class<?> main = Class.forName("com.sun.tools.javap.Main");
                java.lang.reflect.Method run = main.getMethod("run", String[].class, java.io.PrintWriter.class);
                java.io.PrintWriter out = new java.io.PrintWriter(System.out, true, StandardCharsets.UTF_8);
                Integer code = (Integer) run.invoke(null, javapArgs.toArray(new String[0]), out);
                out.flush();
                if (code != null && code != 0) {
                    System.exit(code);
                }
            }
        } else if (command.equals("find")) {
            // args: <zip> find <classRegex> <methodRegex> [returnTypeRegex]
            // Loads classes without initialization and prints matching declared methods.
            Pattern classPattern = Pattern.compile(unescape(args[2]));
            Pattern methodPattern = Pattern.compile(unescape(args[3]));
            Pattern returnPattern = Pattern.compile(args.length > 4 ? unescape(args[4]) : ".*");
            java.net.URL root = new java.io.File(zipPath).toURI().toURL();
            try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[]{root},
                    ClassLoader.getPlatformClassLoader());
                 ZipFile zip = new ZipFile(zipPath)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String entryName = entries.nextElement().getName();
                    if (!entryName.endsWith(".class")) {
                        continue;
                    }
                    String name = entryName.substring(0, entryName.length() - 6).replace('/', '.');
                    if (!classPattern.matcher(name).find()) {
                        continue;
                    }
                    try {
                        Class<?> type = Class.forName(name, false, loader);
                        for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                            if (!methodPattern.matcher(method.getName()).find()) {
                                continue;
                            }
                            if (!returnPattern.matcher(method.getReturnType().getName()).find()) {
                                continue;
                            }
                            StringBuilder sig = new StringBuilder();
                            sig.append(type.getName()).append(" :: ");
                            if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                                sig.append("static ");
                            }
                            sig.append(method.getReturnType().getTypeName()).append(' ')
                                    .append(method.getName()).append('(');
                            Class<?>[] parameters = method.getParameterTypes();
                            for (int i = 0; i < parameters.length; i++) {
                                if (i > 0) sig.append(',');
                                sig.append(parameters[i].getTypeName());
                            }
                            sig.append(')');
                            System.out.println(esc(sig.toString()));
                        }
                    } catch (Throwable ignored) {
                        // Classes with missing optional dependencies are skipped.
                    }
                }
            }
        } else {
            System.err.println("unknown command " + command);
            System.exit(2);
        }
    }

    private static String unescape(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 5 < value.length() && value.charAt(i + 1) == 'u') {
                try {
                    int code = Integer.parseInt(value.substring(i + 2, i + 6), 16);
                    result.append((char) code);
                    i += 5;
                    continue;
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
            result.append(c);
        }
        return result.toString();
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static String esc(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character >= 32 && character < 127) {
                result.append(character);
            } else {
                result.append(String.format("U+%04X", (int) character));
            }
        }
        return result.toString();
    }
}
