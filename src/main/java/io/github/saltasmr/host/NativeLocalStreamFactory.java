/*
 * Salt ASMR One - host integration.
 *
 * Creates a native BASS stream that reads a downloaded local audio file through
 * RandomAccessFile-backed callbacks (the same no-buffer file-proc mechanism the host uses for its
 * own HTTP range streams). No loopback server, socket or network request is involved.
 */
package io.github.saltasmr.host;

import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.xuncorp.voxzen.cast.BassFileProcs;
import com.xuncorp.voxzen.cast.BassFileStreamRuntime;
import com.xuncorp.voxzen.cast.BassFileUserLibrary;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import kotlin.jvm.functions.Function2;

/**
 * Local-file stream factory. Every create call opens its own {@link RandomAccessFile}; BASS invokes
 * the length/seek/read/close callbacks, so playback and seeking stay inside the local disk and work
 * offline. Native handles are owned by the host; this factory only keeps callback objects alive and
 * releases file descriptors when the host frees the stream or the adapter closes.
 */
final class NativeLocalStreamFactory implements HostStreamAdapter.LocalStreamFactory {
    private final ClassLoader loader;
    private final Set<LocalStream> streams = ConcurrentHashMap.newKeySet();
    private volatile Object streamInstance;
    private volatile BassFileStreamRuntime defaultRuntime;
    private volatile Method getLibrary;
    private volatile boolean closed;

    NativeLocalStreamFactory(ClassLoader loader) {
        this.loader = loader;
    }

    @Override
    public Object create(Path audioFile, int flags) throws Exception {
        if (closed) throw new CancellationException("Local stream factory stopped");
        RandomAccessFile file = new RandomAccessFile(audioFile.toFile(), "r");
        long length;
        try {
            length = file.length();
        } catch (IOException failure) {
            closeQuietly(file);
            throw failure;
        }
        if (length <= 0) {
            closeQuietly(file);
            throw new IOException("Local audio file empty");
        }
        LocalStream stream = new LocalStream(file, length);
        streams.add(stream);
        try {
            BassFileProcs procs = stream.procs;
            BassFileStreamRuntime runtime = defaultRuntime();
            Function2 createStream = runtime.getCreateStream();
            Object result = createStream.invoke(Integer.valueOf(flags), procs);
            int handle = result instanceof Number number ? number.intValue() : 0;
            if (handle != 0) {
                stream.handle = handle;
                return Integer.valueOf(handle);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            // Fall through to the direct file API below.
        }
        int direct = directFileStream(audioFile, flags);
        if (direct != 0) {
            // BASS opens the file itself; the RandomAccessFile is no longer needed.
            stream.direct = true;
            stream.close();
            return Integer.valueOf(direct);
        }
        stream.close();
        throw new IOException("Local audio stream unavailable");
    }

    private BassFileStreamRuntime defaultRuntime() throws ReflectiveOperationException {
        BassFileStreamRuntime current = defaultRuntime;
        if (current != null) return current;
        synchronized (this) {
            current = defaultRuntime;
            if (current != null) return current;
            Object instance = streamInstance();
            Method method = instance.getClass().getDeclaredMethod("defaultRuntime");
            if (!method.trySetAccessible()) throw new IllegalAccessException("Native runtime inaccessible");
            Object value = method.invoke(instance);
            if (!(value instanceof BassFileStreamRuntime runtime)) {
                throw new IllegalAccessException("Native runtime unavailable");
            }
            current = runtime;
            defaultRuntime = current;
            return current;
        }
    }

    private Object streamInstance() throws ReflectiveOperationException {
        Object current = streamInstance;
        if (current != null) return current;
        synchronized (this) {
            current = streamInstance;
            if (current != null) return current;
            Class<?> type = Class.forName(HostProbe.STREAM, false, loader);
            current = type.getField("INSTANCE").get(null);
            streamInstance = current;
            return current;
        }
    }

    /** Secondary path: BASS_StreamCreateFile opens the local file natively (no callbacks). */
    private int directFileStream(Path audioFile, int flags) {
        try {
            Object instance = streamInstance();
            Method libraryMethod = getLibrary;
            if (libraryMethod == null) {
                libraryMethod = instance.getClass().getDeclaredMethod("getLibrary");
                if (!libraryMethod.trySetAccessible()) return 0;
                getLibrary = libraryMethod;
            }
            Object library = libraryMethod.invoke(instance);
            if (!(Proxy.getInvocationHandler(library) instanceof Library.Handler handler)) return 0;
            NativeLibrary nativeLibrary = handler.getNativeLibrary();
            Function create = nativeLibrary.getFunction("BASS_StreamCreateFile");
            // 0x80000000 = BASS_UNICODE.
            return create.invokeInt(new Object[]{0, new WString(audioFile.toString()), 0L, 0L,
                    flags | 0x80000000});
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return 0;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // Do not drop callback objects: BASS still owns the native handles and may call them until
        // the host frees the stream. Release the file descriptors, keep callbacks reachable, and
        // let each stream's close-proc remove it later.
        for (LocalStream stream : streams) stream.releaseFile();
    }

    /** One native stream's file/callback lifetime; kept referenced while BASS uses the callbacks. */
    private final class LocalStream implements AutoCloseable {
        final RandomAccessFile file;
        final long length;
        final byte[] readBuffer = new byte[64 * 1024];
        final BassFileProcs procs = new BassFileProcs();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile int handle;
        volatile boolean direct;

        LocalStream(RandomAccessFile file, long length) {
            this.file = file;
            this.length = length;
            procs.length = user -> length;
            procs.seek = (offset, user) -> {
                synchronized (this) {
                    if (closed.get() || offset < 0 || offset > length) return false;
                    try {
                        file.seek(offset);
                        return true;
                    } catch (IOException failure) {
                        return false;
                    }
                }
            };
            procs.read = (buffer, requested, user) -> {
                if (buffer == null || requested <= 0) return 0;
                synchronized (this) {
                    if (closed.get()) return 0;
                    int total = 0;
                    try {
                        while (total < requested) {
                            long remaining = length - file.getFilePointer();
                            if (remaining <= 0) break;
                            int chunk = (int) Math.min(Math.min(readBuffer.length, requested - total), remaining);
                            int read = file.read(readBuffer, 0, chunk);
                            if (read <= 0) break;
                            buffer.write((long) total, readBuffer, 0, read);
                            total += read;
                        }
                    } catch (IOException failure) {
                        return 0;
                    }
                    return total;
                }
            };
            procs.close = user -> close();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            streams.remove(this);
            if (!direct) closeQuietly(file);
            handle = 0;
        }

        /** Adapter shutdown: release the descriptor but keep callbacks alive for BASS. */
        void releaseFile() {
            if (!direct) closeQuietly(file);
        }
    }

    private static void closeQuietly(RandomAccessFile file) {
        try {
            file.close();
        } catch (IOException ignored) {
            // Best effort: the stream is already terminal.
        }
    }

    /** Readable diagnostics only; never includes the local path. */
    static String describe(Path audioFile) {
        Path name = audioFile == null ? null : audioFile.getFileName();
        return name == null ? "local audio" : name.toString();
    }
}
