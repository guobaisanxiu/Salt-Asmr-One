/*
 * Salt ASMR One - host integration.
 *
 * Ported from Salt Extend Online (https://github.com/YGHFv/Salt-Extend-Online),
 * Copyright (C) Salt Extend Online contributors, GNU GPL v3.0.
 * Rewritten for Salt ASMR One. See docs/HOST_ABI_REPORT.md for provenance and results.
 */
package io.github.saltasmr.host;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Passive host profile check. Never initializes a host class, never reads a controller singleton
 * and never changes native state. The profile fingerprints (SHA-256 of every host class file) are
 * verified together with the exact reflective entry points used by this plugin.
 */
public final class HostProbe {
    public static final String PROFILE_RESOURCE = "/host-profiles/windows-steam-1.20.0.properties";
    public static final String ITEM = "com.xuncorp.pisces.PiscesMediaItem";
    public static final String PLAYER = "com.xuncorp.pisces.PiscesPlayer";
    public static final String ENGINE = "com.xuncorp.pisces.\u0529";
    public static final String CONTROLLER = "com.xuncorp.voxzen.service.PlaybackController";
    public static final String SERVICE = "com.xuncorp.voxzen.service.PlaybackService";
    public static final String SERVICE_SIMPLE = "androidx.compose.ui.\u0cbd";
    public static final String INTERCEPTOR = "com.xuncorp.pisces.bass.BassStreamInterceptor";
    public static final String PLATFORM_CONTEXT = "com.xuncorp.pisces.PlatformContext";
    public static final String STREAM = "com.xuncorp.voxzen.cast.HttpRangeBassStream";
    public static final String STREAM_OWNER = "com.xuncorp.voxzen.cast.HttpRangeStreamOwner";
    public static final String STREAM_RUNTIME = "com.xuncorp.voxzen.cast.BassFileStreamRuntime";
    public static final String CONTINUATION = "kotlin.coroutines.Continuation";

    /** Item getters in constructor parameter order: id, title, artist, album, albumArtist, path. */
    public static final String ID = "\u037f";
    public static final String TITLE = "\u0528";
    public static final String ARTIST = "\u0529";
    public static final String ALBUM = "\u052a";
    public static final String ALBUM_ARTIST = "\u052b";
    public static final String PATH = "\u052c";
    private static final String[] ITEM_GETTERS = {ID, TITLE, ARTIST, ALBUM, ALBUM_ARTIST, PATH};

    public record Check(String name, boolean passed, String detail) { }

    public record Result(boolean matched, String detail, MediaFactory mediaFactory, Abi abi,
                         List<Check> checks) {
        public Result {
            checks = List.copyOf(checks);
        }
        public boolean allPassed() {
            return checks.stream().allMatch(Check::passed);
        }
    }

    /** Validated constructor mapping only; creating an item does not enqueue anything. */
    public static final class MediaFactory {
        private final Constructor<?> constructor;
        private final Method[] getters;

        private MediaFactory(Constructor<?> constructor, Method[] getters) {
            this.constructor = constructor;
            this.getters = getters.clone();
        }

        public Object create(String id, String title, String artist, String album, String albumArtist,
                             String path) throws ReflectiveOperationException {
            return constructor.newInstance(id, title, artist, album, albumArtist, path);
        }

        /** Reads id, title, artist, album, albumArtist, path in that order. */
        public String[] read(Object item) throws ReflectiveOperationException {
            String[] values = new String[getters.length];
            for (int index = 0; index < getters.length; index++) {
                values[index] = (String) getters[index].invoke(item);
            }
            return values;
        }

        public String id(Object item) throws ReflectiveOperationException {
            return (String) getters[0].invoke(item);
        }

        public String path(Object item) throws ReflectiveOperationException {
            return (String) getters[5].invoke(item);
        }
    }

    /** Validated reflective entry points; only built when every check passed. */
    public static final class Abi {
        public final ClassLoader loader;
        public final Class<?> controllerClass;
        public final Class<?> serviceClass;
        public final Class<?> playerClass;
        public final Class<?> mediaItemClass;
        public final Class<?> engineClass;
        public final Class<?> interceptorClass;
        public final Field controllerInstance;
        public final Field controllerService;
        public final Field servicePlayer;
        public final Method serviceGetPlayer;
        public final Method controllerSetQueue;
        public final Method controllerAddToPlay;
        public final Method controllerPlay;
        public final Method controllerRefreshCover;
        public final Method controllerUpdateItems;
        public final Method playerCurrentItem;
        public final Method playerPlayCommand;
        public final Method playerState;
        public final Method itemId;
        public final Method itemPath;

        private Abi(ClassLoader loader, Class<?> controllerClass, Class<?> serviceClass,
                    Class<?> playerClass, Class<?> mediaItemClass, Class<?> engineClass,
                    Class<?> interceptorClass, Field controllerInstance, Field controllerService,
                    Field servicePlayer, Method serviceGetPlayer, Method controllerSetQueue,
                    Method controllerAddToPlay, Method controllerPlay, Method controllerRefreshCover,
                    Method controllerUpdateItems, Method playerCurrentItem, Method playerPlayCommand,
                    Method playerState, Method itemId, Method itemPath) {
            this.loader = loader;
            this.controllerClass = controllerClass;
            this.serviceClass = serviceClass;
            this.playerClass = playerClass;
            this.mediaItemClass = mediaItemClass;
            this.engineClass = engineClass;
            this.interceptorClass = interceptorClass;
            this.controllerInstance = controllerInstance;
            this.controllerService = controllerService;
            this.servicePlayer = servicePlayer;
            this.serviceGetPlayer = serviceGetPlayer;
            this.controllerSetQueue = controllerSetQueue;
            this.controllerAddToPlay = controllerAddToPlay;
            this.controllerPlay = controllerPlay;
            this.controllerRefreshCover = controllerRefreshCover;
            this.controllerUpdateItems = controllerUpdateItems;
            this.playerCurrentItem = playerCurrentItem;
            this.playerPlayCommand = playerPlayCommand;
            this.playerState = playerState;
            this.itemId = itemId;
            this.itemPath = itemPath;
        }
    }

    private HostProbe() { }

    public static Result inspect(ClassLoader hostLoader) {
        List<Check> checks = new ArrayList<>();
        if (hostLoader == null) {
            checks.add(new Check("profile.loader", false, "missing class loader"));
            return new Result(false, "Host probe failed: no class loader", null, null, checks);
        }
        Properties profile;
        Map<String, Class<?>> classes = new TreeMap<>();
        try {
            profile = loadProfile(hostLoader);
        } catch (IOException failure) {
            checks.add(new Check("profile.load", false, failure.getClass().getSimpleName()));
            return new Result(false, "Host probe failed: profile unavailable", null, null, checks);
        }
        List<String> classKeys = new ArrayList<>();
        for (String key : profile.stringPropertyNames()) {
            if (key.startsWith("class.")) classKeys.add(key);
        }
        classKeys.sort(String::compareTo);
        checks.add(new Check("profile.classes", classKeys.size() == 20,
                classKeys.size() + "/20 fingerprints"));
        if (classKeys.size() != 20) {
            return new Result(false, "Host probe failed: incomplete profile", null, null, checks);
        }
        checks.add(new Check("profile.version", true,
                profile.getProperty("profile.channel", "?") + " "
                        + profile.getProperty("profile.version", "?") + " "
                        + profile.getProperty("profile.id", "?")));
        String packageSha = profile.getProperty("profile.packageSha256", "");
        checks.add(new Check("profile.package-sha256", packageSha.matches("[0-9a-fA-F]{64}"),
                packageSha.isEmpty() ? "missing" : packageSha));
        int hashed = 0;
        String hashFailure = null;
        for (String key : classKeys) {
            String name = key.substring("class.".length());
            try {
                Class<?> type = Class.forName(name, false, hostLoader);
                classes.put(name, type);
                String expected = profile.getProperty(key);
                String actual = sha256(hostLoader, name);
                if (expected == null || !expected.equalsIgnoreCase(actual)) {
                    hashFailure = "sha256 mismatch for " + esc(name);
                } else {
                    hashed++;
                }
            } catch (ReflectiveOperationException | LinkageError | IOException failure) {
                hashFailure = failure.getClass().getSimpleName() + " loading " + esc(name);
            }
        }
        checks.add(new Check("profile.sha256", hashFailure == null,
                hashFailure == null ? hashed + "/20 class files verified" : hashFailure));
        if (hashFailure != null) {
            return new Result(false, "Host probe failed: " + hashFailure, null, null, checks);
        }
        try {
            Class<?> item = classes.get(ITEM);
            Constructor<?> constructor = item.getConstructor(
                    String.class, String.class, String.class, String.class, String.class, String.class);
            checks.add(new Check("PiscesMediaItem.<init>", true, "(String,String,String,String,String,String)"));

            Method[] getters = new Method[ITEM_GETTERS.length];
            for (int index = 0; index < ITEM_GETTERS.length; index++) {
                getters[index] = method(item, ITEM_GETTERS[index], String.class);
            }
            checks.add(new Check("PiscesMediaItem.getters", true,
                    "id/title/artist/album/albumArtist/path readable"));

            Class<?> controller = classes.get(CONTROLLER);
            Class<?> service = classes.get(SERVICE);
            Class<?> player = classes.get(PLAYER);
            Class<?> engine = classes.get(ENGINE);
            Class<?> interceptor = classes.get(INTERCEPTOR);
            Class<?> simple = Class.forName(SERVICE_SIMPLE, false, hostLoader);
            Class<?> continuation = Class.forName(CONTINUATION, false, hostLoader);
            Class<?> platformContext = Class.forName(PLATFORM_CONTEXT, false, hostLoader);
            Class<?> stream = Class.forName(STREAM, false, hostLoader);
            Class<?> owner = Class.forName(STREAM_OWNER, false, hostLoader);
            Class<?> runtime = Class.forName(STREAM_RUNTIME, false, hostLoader);

            Field instance = controller.getField("INSTANCE");
            if (!Modifier.isStatic(instance.getModifiers()) || instance.getType() != controller) {
                throw new IllegalStateException("PlaybackController.INSTANCE changed");
            }
            checks.add(new Check("PlaybackController.INSTANCE", true, "static PlaybackController"));

            Field serviceField = controller.getDeclaredField("service");
            if (!Modifier.isStatic(serviceField.getModifiers()) || !Modifier.isFinal(serviceField.getModifiers())
                    || serviceField.getType() != service || !serviceField.trySetAccessible()) {
                throw new IllegalStateException("PlaybackController.service changed");
            }
            checks.add(new Check("PlaybackController.service", true, "static final PlaybackService"));

            Method setQueue = method(controller, "setPlaybackQueue", void.class, List.class, int.class);
            Method addToPlay = method(controller, "addToPlay", void.class, item);
            Method play = method(controller, "play", void.class);
            Method refreshCover = method(controller, "refreshCurrentCover", void.class);
            Method updateItems = method(controller, "updateMediaItems", void.class,
                    java.lang.reflect.Array.newInstance(item, 0).getClass());
            checks.add(new Check("PlaybackController.queue", true,
                    "setPlaybackQueue(List,int), addToPlay(item), play(), updateMediaItems(item[])"));
            checks.add(new Check("PlaybackController.refreshCurrentCover", true, "void refreshCurrentCover()"));

            // Queue-start reassertion targets; a missing one disables the optional start binding.
            for (String action : List.of("pause", "stop", "previous", "next", "play",
                    "releaseAudioEngine", "clearPlaybackQueue")) {
                method(controller, action, void.class);
            }
            method(controller, "playMusicAt", void.class, int.class, boolean.class);
            method(controller, "seekTo", void.class, long.class);
            method(controller, "seekToQueued", void.class, long.class);
            checks.add(new Check("PlaybackController.start-hooks", true,
                    "pause/stop/previous/next/play/releaseAudioEngine/clearPlaybackQueue/playMusicAt/seekTo/seekToQueued"));

            if (service.getSuperclass() != simple) {
                throw new IllegalStateException("PlaybackService superclass changed");
            }
            Method getPlayer = method(simple, "getPlayer", player);
            Field playerField = simple.getDeclaredField("player");
            if (playerField.getType() != player || !Modifier.isFinal(playerField.getModifiers())
                    || !playerField.trySetAccessible()) {
                throw new IllegalStateException("PlaybackService.player lifetime changed");
            }
            Method onPlayerSet = service.getDeclaredMethod("onPlayerSet", player);
            if (onPlayerSet.getReturnType() != void.class || Modifier.isStatic(onPlayerSet.getModifiers())
                    || Modifier.isAbstract(onPlayerSet.getModifiers()) || Modifier.isNative(onPlayerSet.getModifiers())) {
                throw new IllegalStateException("PlaybackService.onPlayerSet changed");
            }
            checks.add(new Check("PlaybackService.onPlayerSet", true, "void onPlayerSet(PiscesPlayer)"));
            checks.add(new Check("PlaybackService.getPlayer", true, "PiscesPlayer getPlayer()"));

            Method currentItem = method(player, "\u0796", item);
            Method state = player.getMethod("\u0798");
            if (!state.getReturnType().isEnum() || Modifier.isStatic(state.getModifiers())) {
                throw new IllegalStateException("PiscesPlayer state changed");
            }
            Method playCommand = method(player, "\u07fe", Object.class);
            method(player, "\u07ff", Object.class);
            method(player, "\u0860", Object.class);
            method(player, "\u0861", Object.class);
            method(player, "\u0862", Object.class);
            method(player, "\u0863", Object.class);
            method(player, "\u0529", Object.class, long.class);
            method(player, "\u052a", Object.class, long.class);
            method(player, "\u0529", Object.class, item);
            method(player, "\u0588", Object.class, continuation);
            Method loaded = player.getDeclaredMethod("\u07a3");
            if (loaded.getReturnType() != void.class || Modifier.isStatic(loaded.getModifiers())) {
                throw new IllegalStateException("PiscesPlayer loaded callback changed");
            }
            checks.add(new Check("PiscesPlayer.callbacks", true,
                    "\\u0796 current, \\u0798 state, \\u07fe play, \\u07a3 onLoaded"));

            if (!interceptor.isInterface()) {
                throw new IllegalStateException("BassStreamInterceptor is not an interface");
            }
            method(interceptor, "createStream-_2kQ-ls", Object.class, platformContext, item,
                    long.class, long.class, int.class, continuation);
            checks.add(new Check("BassStreamInterceptor.createStream", true,
                    "createStream-_2kQ-ls(PlatformContext, PiscesMediaItem, long, long, int, Continuation)"));

            if (engine.getSuperclass() != player) {
                throw new IllegalStateException("Pisces engine superclass changed");
            }
            Field propertiesField = engine.getDeclaredField("\u0528");
            Field coordinatorField = engine.getDeclaredField("\u0786");
            Field hashField = engine.getDeclaredField("\u0789");
            if (!propertiesField.trySetAccessible() || !coordinatorField.trySetAccessible()
                    || !hashField.trySetAccessible()) {
                throw new IllegalStateException("Pisces engine interceptor owners inaccessible");
            }
            Class<?> propertiesType = propertiesField.getType();
            Class<?> coordinatorType = coordinatorField.getType();
            Class<?> hashType = hashField.getType();
            requireListField(propertiesType, "\u052f");
            Class<?> morvaniumType = coordinatorType.getDeclaredField("\u0528").getType();
            requireListField(morvaniumType, "\u0529");
            requireListField(hashType, "\u052a");
            checks.add(new Check("interceptor.slots", true,
                    "properties.\\u052f, coordinator.\\u0528.\\u0529, hash.\\u052a are java.util.List"));

            Field streamInstance = stream.getField("INSTANCE");
            if (!Modifier.isStatic(streamInstance.getModifiers()) || streamInstance.getType() != stream) {
                throw new IllegalStateException("HttpRangeBassStream.INSTANCE changed");
            }
            method(stream, "create-BWLJW6A$Voxzen_composeApp", Object.class,
                    String.class, int.class, runtime, owner);
            java.lang.reflect.Method defaultRuntime = stream.getDeclaredMethod("defaultRuntime");
            if (defaultRuntime.getReturnType() != runtime || !defaultRuntime.trySetAccessible()) {
                throw new IllegalStateException("HttpRangeBassStream.defaultRuntime changed");
            }
            owner.getField("Unspecified");
            checks.add(new Check("HttpRangeBassStream", true,
                    "INSTANCE, create-BWLJW6A$Voxzen_composeApp, defaultRuntime, owner Unspecified"));

            Class<?> result = Class.forName("kotlin.Result", false, hostLoader);
            Method box = result.getMethod("box-impl", Object.class);
            if (!Modifier.isStatic(box.getModifiers())) {
                throw new IllegalStateException("kotlin.Result.box-impl changed");
            }
            java.lang.reflect.Method ensureActive = Class.forName("kotlinx.coroutines.JobKt", false, hostLoader)
                    .getMethod("ensureActive", Class.forName("kotlin.coroutines.CoroutineContext", false, hostLoader));
            if (!Modifier.isStatic(ensureActive.getModifiers())) {
                throw new IllegalStateException("JobKt.ensureActive changed");
            }
            checks.add(new Check("kotlin.bridge", true, "Result.box-impl, JobKt.ensureActive"));

            MediaFactory factory = new MediaFactory(constructor, getters);
            Abi abi = new Abi(hostLoader, controller, service, player, item, engine, interceptor,
                    instance, serviceField, playerField, getPlayer, setQueue, addToPlay, play,
                    refreshCover, updateItems, currentItem, playCommand, state,
                    getters[0], getters[5]);
            String detail = "Host " + profile.getProperty("profile.channel", "?") + " "
                    + profile.getProperty("profile.version", "?") + ": 20/20 fingerprints and native entry "
                    + "signatures verified; playback is not connected by this probe";
            return new Result(true, detail, factory, abi, checks);
        } catch (ReflectiveOperationException | LinkageError | IllegalArgumentException
                 | SecurityException failure) {
            checks.add(new Check("host.signatures", false, describe(failure)));
            return new Result(false, "Host probe failed: " + describe(failure), null, null, checks);
        }
    }

    private static Properties loadProfile(ClassLoader loader) throws IOException {
        Properties profile = new Properties();
        try (InputStream input = loader.getResourceAsStream(PROFILE_RESOURCE.substring(1))) {
            if (input == null) throw new IOException("Missing host capability list");
            profile.load(input);
        }
        return profile;
    }

    private static String sha256(ClassLoader loader, String className) throws IOException {
        String resource = className.replace('.', '/') + ".class";
        try (InputStream input = loader.getResourceAsStream(resource)) {
            if (input == null) throw new IOException("Missing class resource");
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IOException("SHA-256 unavailable", impossible);
            }
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    private static void requireListField(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        if (field.getType() != List.class || !field.trySetAccessible()) {
            throw new IllegalArgumentException("Interceptor slot is not an accessible java.util.List");
        }
    }

    private static Method method(Class<?> type, String name, Class<?> result, Class<?>... parameters)
            throws NoSuchMethodException {
        Method method = type.getMethod(name, parameters);
        if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers())) {
            throw new IllegalArgumentException("Host method signature changed: " + esc(name));
        }
        return method;
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /** Renders obfuscated names as {@code U+XXXX} so diagnostics stay ASCII-safe. */
    static String esc(String value) {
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
