package com.elegy.container.guest;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Resource-only parent for the final InMemoryDexClassLoader. It never defines any classes. */
final class ApkResourceClassLoader extends ClassLoader implements Closeable {
    private final List<Archive> archives;

    ApkResourceClassLoader(ClassLoader parent, List<Archive> archives) {
        super(parent);
        this.archives = List.copyOf(archives);
    }

    @Override protected URL findResource(String name) {
        String entry = normalize(name);
        if (entry != null) for (Archive archive : archives) {
            URL url = archive.find(entry);
            if (url != null) return url;
        }
        return null;
    }

    @Override protected Enumeration<URL> findResources(String name) {
        String entry = normalize(name);
        if (entry == null) return Collections.emptyEnumeration();
        List<URL> matches = new ArrayList<>();
        for (Archive archive : archives) {
            URL url = archive.find(entry);
            if (url != null) matches.add(url);
        }
        return Collections.enumeration(matches);
    }

    private static String normalize(String name) {
        int start = 0;
        while (start < name.length() && name.charAt(start) == '/') start++;
        String entry = name.substring(start);
        if (entry.isEmpty() || entry.indexOf('\\') >= 0 || entry.indexOf('\0') >= 0
                || entry.equals("..") || entry.startsWith("../") || entry.endsWith("/..")
                || entry.contains("/../")) return null;
        return entry;
    }

    @Override public void close() {
        closeArchives(archives);
    }

    static void closeArchives(List<Archive> archives) {
        for (Archive archive : archives) {
            try { archive.close(); } catch (IOException ignored) {}
        }
    }

    static final class Archive extends URLStreamHandler implements Closeable {
        private final String prefix;
        private final File pinnedFile;
        private final Closeable pin;
        private final JarFile jar;

        Archive(File stagedFile, File pinnedFile, Closeable pin) throws IOException {
            this.prefix = stagedFile.toURI().toASCIIString().replace("!", "%21") + "!/";
            this.pinnedFile = pinnedFile;
            this.pin = pin;
            // The slot already verified the APK digest. Keep one read-only ZIP index per APK.
            jar = new JarFile(pinnedFile, false);
        }

        URL find(String name) {
            if (jar.getJarEntry(name) == null) return null;
            try {
                // Encode UTF-8 bytes without changing the ZIP entry's Unicode normalization.
                String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8.name())
                        .replace("+", "%20").replace("%2F", "/");
                return new URL("jar", null, -1, prefix + encoded, this);
            } catch (IOException e) {
                throw new IllegalStateException("invalid APK resource URL", e);
            }
        }

        @Override protected URLConnection openConnection(URL url) throws IOException {
            // The URL identifies the staged APK, but opening it must never re-resolve that path.
            return new JarURLConnection(url) {
                private JarEntry entry;
                private JarFile uncached;

                @Override public void connect() throws IOException {
                    if (connected) return;
                    String name = getEntryName();
                    if (url.getFile().startsWith(prefix) && name != null && name.equals(normalize(name))) {
                        entry = jar.getJarEntry(name);
                    }
                    if (entry == null) throw new FileNotFoundException("APK resource entry not found");
                    connected = true;
                }

                @Override public JarFile getJarFile() throws IOException {
                    connect();
                    if (getUseCaches()) return jar;
                    if (uncached == null) uncached = new JarFile(pinnedFile, false);
                    return uncached;
                }

                @Override public InputStream getInputStream() throws IOException {
                    JarFile source = getJarFile();
                    if (source == jar) return jar.getInputStream(entry);
                    try {
                        return new FilterInputStream(source.getInputStream(entry)) {
                            @Override public void close() throws IOException {
                                try { super.close(); } finally { source.close(); }
                            }
                        };
                    } catch (IOException | RuntimeException e) {
                        try { source.close(); } catch (IOException close) { e.addSuppressed(close); }
                        throw e;
                    }
                }

                @Override public long getContentLengthLong() {
                    try {
                        connect();
                        return entry.getSize();
                    } catch (IOException ignored) {
                        return -1;
                    }
                }
            };
        }

        @Override public void close() throws IOException {
            try { jar.close(); } finally { if (pin != null) pin.close(); }
        }
    }
}
