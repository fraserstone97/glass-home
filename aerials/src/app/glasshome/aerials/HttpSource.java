package app.glasshome.aerials;

import android.media.MediaDataSource;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A video streamed straight from Apple in 4 MB ranged chunks, fed to MediaPlayer. This TV's
 * media server can't fetch these files itself, so the app does it over a normal connection.
 * Apple's files keep their index at the very end, so with the size known up front (aerials.json)
 * the last chunk is fetched straight away, alongside the first. Once the player has read the
 * index it reads in order: the next ten chunks (some 35 seconds; fewer where an app gets less memory) are fetched ahead, to ride out
 * a slow spell on weak Wi-Fi, and only the last one played is kept. The player comes back to the index
 * every few seconds, so that stays: fetched again each time, it froze the picture on a slow connection.
 */
final class HttpSource extends MediaDataSource {

    static final int CHUNK = 4 << 20, KEEP = 1;
    /** Two clips' worth take about half of what the app may have. */
    static final int AHEAD = (int) Math.max(4, Math.min(10, Runtime.getRuntime().maxMemory() * 55 / 100 / (2 * CHUNK) - 2));

    /** How many chunks to fetch ahead now: fewer once another clip needs the connection more. */
    volatile int ahead = AHEAD;

    final String url;
    final ExecutorService pool = Executors.newFixedThreadPool(2);
    final Map<Long, Future<byte[]>> chunks = new HashMap<>();
    /** The chunks holding the index: read from far past where the film is. */
    final Set<Long> index = new HashSet<>();
    final long size;
    /**
     * The player has been past the first chunk (to the index, or on through the film). Until then
     * nothing is read ahead, so the first chunk and the index never queue behind 8 MB of it.
     */
    boolean indexed;
    /** The chunk of the film the player last read from. */
    volatile long reading;
    volatile boolean closed;

    /** A file of a known size. */
    private HttpSource(String url, long size) {
        this.url = url;
        this.size = size;
    }

    /**
     * A clip to play. Its index is fetched now, or comes from disk with its first chunks when they
     * were kept there (parts, the index last; see AerialPlayer.keepStarts).
     */
    HttpSource(String url, long size, File[] parts) {
        this(url, size);
        if (parts == null) {
            prefetch(lastChunk());
            return;
        }
        for (int i = 0; i < parts.length - 1; i++) kept(i, parts[i]);
        kept(lastChunk(), parts[parts.length - 1]);
    }

    /**
     * Saves a clip's first chunks and its last to files, to start it from later. Blocking:
     * for a background thread. Each part waits for its turn first.
     */
    static void save(String url, long size, File[] parts, Runnable turn) throws IOException {
        HttpSource s = new HttpSource(url, size);
        try {
            for (int i = 0; i < parts.length; i++) {
                turn.run();
                write(s.fetch(i == parts.length - 1 ? s.lastChunk() : i), parts[i]);
            }
        } finally {
            s.close();
        }
    }

    /** Written whole and then renamed, so a half-written file is never taken for a start. */
    static void write(byte[] b, File f) throws IOException {
        File part = new File(f.getPath() + ".part");
        try (FileOutputStream o = new FileOutputStream(part)) {
            o.write(b);
        }
        if (!part.renameTo(f)) throw new IOException("rename " + f);
    }

    long lastChunk() {
        return (size - 1) / CHUNK;
    }

    @Override
    public long getSize() {
        return size;
    }

    @Override
    public int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
        if (closed) throw new IOException("closed");
        long total = getSize();
        if (position >= total) return -1;
        int done = 0;
        while (done < length && position + done < total) {
            long at = position + done;
            long i = at / CHUNK;
            reached(i);
            byte[] data = chunk(i);
            if (i > 0) indexed = true;
            if (indexed) ready(ahead);
            int from = (int) (at - i * CHUNK);
            int n = Math.min(length - done, data.length - from);
            if (n <= 0) break;
            System.arraycopy(data, from, buffer, offset + done, n);
            done += n;
        }
        return done;
    }

    /** The player is reading from a chunk: notes where it is in the film, and lets go of what it's past. */
    synchronized void reached(long i) {
        if (i > reading + AHEAD + 1) index.add(i);
        if (index.contains(i)) return;
        reading = i;
        chunks.keySet().removeIf(c -> !index.contains(c) && c != lastChunk() && (c < i - KEEP || c > i + AHEAD));
    }

    /**
     * Whether the chunk being read and the next n are all here (fewer, near the end). Sets them
     * going if they aren't.
     */
    synchronized boolean ready(int n) {
        if (closed) return false;
        indexed = true;
        boolean all = true;
        for (long i = reading; i <= Math.min(lastChunk(), reading + n); i++) all &= prefetch(i).isDone();
        return all;
    }

    byte[] chunk(long index) throws IOException {
        try {
            return prefetch(index).get();
        } catch (Exception e) {
            synchronized (this) {
                chunks.remove(index);
            }
            throw new IOException(e);
        }
    }

    /** A chunk's download: started now, unless it is already on its way or kept. */
    synchronized Future<byte[]> prefetch(long index) {
        Future<byte[]> f = chunks.get(index);
        if (f == null) {
            f = pool.submit(() -> fetch(index));
            chunks.put(index, f);
        }
        return f;
    }

    /** A chunk kept on disk, read on the pool and then deleted; fetched as usual if it won't read whole. */
    synchronized void kept(long index, File f) {
        long length = Math.min(size, (index + 1) * CHUNK) - index * CHUNK;
        chunks.put(index, pool.submit(() -> {
            byte[] b = null;
            try {
                b = new byte[(int) f.length()];
                try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
                    in.readFully(b);
                }
            } catch (IOException ignored) {
                // fetched instead
            }
            f.delete();
            return b != null && b.length == length ? b : fetch(index);
        }));
    }

    byte[] fetch(long index) throws IOException {
        long start = index * CHUNK, end = Math.min(size, start + CHUNK) - 1;
        IOException last = null;
        for (int attempt = 0; attempt < 3 && !closed; attempt++) {
            HttpURLConnection c = open();
            c.setRequestProperty("Range", "bytes=" + start + "-" + end);
            try {
                int code = c.getResponseCode();
                if (code >= 500) throw new IOException("HTTP " + code);  // the server's trouble: try again
                // Anything but that part of a file this size (a 416, or a file Apple has replaced
                // since aerials.json was made) won't come right on a retry: the clip fails over to the next.
                String range = c.getHeaderField("Content-Range");
                if (code != 206 || range == null || !range.endsWith("/" + size)) {
                    last = new IOException("HTTP " + code + ", " + range);
                    break;
                }
                try (InputStream in = c.getInputStream()) {
                    byte[] b = new byte[(int) (end - start + 1)];
                    int n = 0, r;
                    while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                    if (n == b.length) return b;
                    last = new IOException("short read");
                }
            } catch (IOException e) {
                last = e;
            } finally {
                c.disconnect();
            }
        }
        throw last != null ? last : new IOException("closed");
    }

    HttpURLConnection open() throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "GlassAerials/1.0 (Android TV)");
        return c;
    }

    @Override
    public void close() {
        closed = true;
        pool.shutdownNow();
        synchronized (this) {
            // A read waiting on a chunk fails now rather than when its download times out.
            for (Future<byte[]> f : chunks.values()) f.cancel(true);
            chunks.clear();
        }
    }
}
