package com.marrow.hostcore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.jar.JarFile;

/**
 * Unified pure Java 8 {@code -javaagent} entrypoint for Marrow across Minecraft
 * 1.7.10, 1.21.1, and 26.1.2 (Java 8..21 JNI and Java 22+ FFM via multi-release JAR).
 *
 * <p>Kept strictly free of static references to {@code com.marrow.bridge.*} so
 * {@link #premain(String, Instrumentation)} appends {@code marrow-bridge-core.jar}
 * to the bootstrap classloader search path before any bridge class links.
 */
public final class HostCoreAgent {
    /** File name of the bootstrap bridge JAR paired with {@code marrow-agent-core.jar}. */
    public static final String BRIDGE_JAR_NAME = "marrow-bridge-core.jar";

    private static final String EMBEDDED_BRIDGE_RESOURCE = "/META-INF/" + BRIDGE_JAR_NAME;
    private static final String BRIDGE_CLASS_NAME = "com.marrow.bridge.MarrowBridge";
    private static final String BOOT_CLASS_NAME = "com.marrow.hostcore.HostCoreAgent$Boot";
    private static final byte[] EMPTY_BYTES = new byte[0];

    /** Internal JVM name of LWJGL 3's GLFW entry-point class. */
    public static final String GLFW_INTERNAL_NAME = "org/lwjgl/glfw/GLFW";

    private static final String BRIDGE_INTERNAL_NAME = "com/marrow/bridge/MarrowBridge";
    private static final String MOJANG_KEY_MAPPING = "net/minecraft/client/KeyMapping";
    private static final String MCP_KEY_BINDING_17 = "net/minecraft/client/settings/KeyBinding";

    private static final int GLFW_FOCUSED = 0x00020001;
    private static final int GLFW_VISIBLE = 0x00020004;
    private static final int GLFW_AUTO_ICONIFY = 0x00020006;
    private static final int GLFW_FOCUS_ON_SHOW = 0x0002000C;
    private static final int GLFW_CURSOR_DISABLED = 0x00034003;
    private static final List<ClassFileHooker.Hook> HEADLESS_GLFW_HOOKS = buildHeadlessGlfwHooks();
    private static final AtomicLong PREMAIN_NS = new AtomicLong();

    /** Returns the monotonic {@code System.nanoTime()} captured at agent {@code premain}, or {@code 0L} if unset. */
    static long premainNanoTime() {
        return PREMAIN_NS.get();
    }

    private static final String[] EXCLUDED_PREFIXES = {
        "java/",
        "javax/",
        "sun/",
        "jdk/",
        "com/sun/",
        "com/marrow/"
    };

    private static List<ClassFileHooker.Hook> buildHeadlessGlfwHooks() {
        List<ClassFileHooker.Hook> hooks = new ArrayList<>(13);
        int[] falseHints = { GLFW_VISIBLE, GLFW_FOCUSED, GLFW_FOCUS_ON_SHOW, GLFW_AUTO_ICONIFY };
        String[] createDescs = {
            "(IILjava/lang/CharSequence;JJ)J",
            "(IILjava/nio/ByteBuffer;JJ)J"
        };
        ClassFileHooker.Arg zero = ClassFileHooker.Arg.iconst(0);
        for (String desc : createDescs) {
            for (int hint : falseHints) {
                hooks.add(ClassFileHooker.Hook.head(
                    "glfwCreateWindow", desc, GLFW_INTERNAL_NAME, "glfwWindowHint", "(II)V",
                    ClassFileHooker.Arg.iconst(hint), zero
                ).asOptional());
            }
        }
        ClassFileHooker.Arg one = ClassFileHooker.Arg.iconst(1);
        for (String m : new String[] { "glfwShowWindow", "glfwFocusWindow", "glfwRequestWindowAttention", "glfwRestoreWindow" }) {
            hooks.add(ClassFileHooker.Hook.headVeto(
                m, "(J)V", "java/lang/Boolean", "logicalAnd", "(ZZ)Z", one, one
            ).asOptional());
        }
        // Veto glfwSetInputMode(window, mode, GLFW_CURSOR_DISABLED) when compare == 0 (invertVeto = true).
        hooks.add(ClassFileHooker.Hook.headVeto(
            "glfwSetInputMode", "(JII)V", "java/lang/Integer", "compare", "(II)I",
            true, false, ClassFileHooker.Arg.iload(3), ClassFileHooker.Arg.iconst(GLFW_CURSOR_DISABLED)
        ).asOptional());
        return List.copyOf(hooks);
    }

    /**
     * Patches {@code org/lwjgl/glfw/GLFW} bytecode so headless runs always force hidden,
     * unfocused window hints before {@code glfwCreateWindow}, veto window show/focus/restore/attention
     * calls, and suppress {@code GLFW_CURSOR_DISABLED} grabs.
     *
     * @return patched classfile bytes, or {@code null} when no target method matched or input is {@code null}
     */
    public static byte[] patchHeadlessGlfw(byte[] classfileBuffer) {
        if (classfileBuffer == null) {
            return null;
        }
        return ClassFileHooker.apply(classfileBuffer, HEADLESS_GLFW_HOOKS, List.of(), ClassFileHooker.offlineResolver(null));
    }

    /** Lightweight {@link ClassFileTransformer} applying {@link #patchHeadlessGlfw(byte[])} to {@code org/lwjgl/glfw/GLFW}. */
    public static final class HeadlessGlfwTransformer implements ClassFileTransformer {
        private final HostDiagRing diag;

        /** Creates a headless GLFW transformer that records errors to {@code diag} when non-null. */
        public HeadlessGlfwTransformer(HostDiagRing diag) {
            this.diag = diag;
        }

        @Override
        public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer
        ) {
            if (!GLFW_INTERNAL_NAME.equals(className) || classfileBuffer == null) {
                return null;
            }
            try {
                return patchHeadlessGlfw(classfileBuffer);
            } catch (Throwable t) {
                if (diag != null) {
                    diag.error("TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                }
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return null;
            }
        }
    }

    /**
     * Patches Minecraft's {@code KeyMapping} ({@code 1.21.1} / {@code 26.1.2}) or
     * {@code KeyBinding} ({@code 1.7.10}) classfile bytes so {@code resetMapping()} /
     * {@code resetKeyBindingArrayAndHash()} restores vanilla lookup entries at its tail and
     * {@code same(KeyMapping)} vetoes disjoint-context / mismatched-modifier Marrow comparisons.
     *
     * @return patched classfile bytes, or {@code null} when no target method matched or input is {@code null}
     */
    private HostCoreAgent() {}

    /** Standard JVM {@code -javaagent} startup entrypoint. */
    public static void premain(String args, Instrumentation inst) {
        PREMAIN_NS.compareAndSet(0L, System.nanoTime());
        try {
            Objects.requireNonNull(inst, "instrumentation");
            Path gameDir = resolveGameDir(parseAgentArgs(args));
            Path agentJar = locateAgentJar();
            ensureBridgeOnBootstrap(inst, agentJar, gameDir);
            Class<?> bootCls = Class.forName(BOOT_CLASS_NAME);
            bootCls.getMethod("install", Instrumentation.class, String.class, Path.class, Path.class)
                .invoke(null, inst, args, agentJar, gameDir);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("[Marrow] HostCoreAgent.premain failed: " + cause);
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("HostCoreAgent.premain failed", cause);
        } catch (Throwable t) {
            System.err.println("[Marrow] HostCoreAgent.premain failed: " + t);
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new IllegalStateException("HostCoreAgent.premain failed", t);
        }
    }

    /** Dynamic JVM attach entrypoint. */
    public static void agentmain(String args, Instrumentation inst) {
        premain(args, inst);
    }

    /** CLI entrypoint supporting {@code --self-test} to verify hostcore initialization and print JSON status. */
    public static void main(String[] args) {
        boolean selfTest = false;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if ("--self-test".equals(args[i])) {
                    selfTest = true;
                } else {
                    System.err.println("[Marrow] Unknown argument: " + args[i] + " (expected --self-test)");
                    System.exit(2);
                }
            }
        }
        if (!selfTest) {
            System.err.println("Usage: java -jar marrow-agent-core.jar --self-test");
            System.exit(2);
        }
        try {
            Class<?> bootCls = Class.forName(BOOT_CLASS_NAME);
            String json = (String) bootCls.getMethod("runSelfTest").invoke(null);
            System.out.println(json);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            System.err.println("[Marrow] self-test failed: " + cause);
            System.exit(1);
        } catch (Throwable t) {
            System.err.println("[Marrow] self-test failed: " + t);
            System.exit(1);
        }
    }

    private static void ensureBridgeOnBootstrap(Instrumentation inst, Path agentJar, Path gameDir) throws IOException {
        try {
            Class.forName(BRIDGE_CLASS_NAME, false, null);
            return;
        } catch (ClassNotFoundException notYetLoaded) {
            System.err.println("[Marrow] Appending " + BRIDGE_JAR_NAME + " to bootstrap classloader search");
        }
        Path bridgeJar = resolveBridgeJar(agentJar, gameDir);
        if (bridgeJar == null) {
            throw new IllegalStateException(
                BRIDGE_JAR_NAME + " not found beside agent JAR or at " + EMBEDDED_BRIDGE_RESOURCE
            );
        }
        // Per Instrumentation.appendToBootstrapClassLoaderSearch, leave JarFile open for the JVM.
        inst.appendToBootstrapClassLoaderSearch(new JarFile(bridgeJar.toFile()));
    }

    static Path locateAgentJar() {
        try {
            CodeSource cs = HostCoreAgent.class.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null) {
                return null;
            }
            return Paths.get(cs.getLocation().toURI());
        } catch (Throwable t) {
            System.err.println("[Marrow] Could not resolve agent JAR location: " + t);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return null;
        }
    }

    static Path resolveBridgeJar(Path agentJar, Path gameDir) throws IOException {
        if (agentJar != null && agentJar.getParent() != null) {
            Path sibling = agentJar.getParent().resolve(BRIDGE_JAR_NAME);
            if (Files.isRegularFile(sibling)) {
                return sibling;
            }
        }
        try (InputStream in = HostCoreAgent.class.getResourceAsStream(EMBEDDED_BRIDGE_RESOURCE)) {
            if (in == null) {
                return null;
            }
            Path dir = gameDir.resolve(".marrow");
            Files.createDirectories(dir);
            Path dst = dir.resolve(BRIDGE_JAR_NAME);
            Path tmp = Files.createTempFile(dir, ".bridge-", ".jar.tmp");
            boolean moved = false;
            try {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException atomicUnsupported) {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
                return dst;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException cleanupErr) {
                        System.err.println("[Marrow] Failed cleaning up temp bridge JAR: " + cleanupErr);
                    }
                }
            }
        }
    }

    static Path resolveSafePath(String raw, String optionName) {
        if (raw == null) {
            throw new IllegalArgumentException(optionName + " path must not be null");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(optionName + " path must not be empty");
        }
        if (trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(optionName + " path contains NUL character");
        }
        int start = 0;
        int len = trimmed.length();
        for (int i = 0; i <= len; i++) {
            if (i == len || trimmed.charAt(i) == '/' || trimmed.charAt(i) == '\\') {
                if (i - start == 2 && trimmed.charAt(start) == '.' && trimmed.charAt(start + 1) == '.') {
                    throw new IllegalArgumentException(optionName + " path must not contain '..' traversal: " + trimmed);
                }
                start = i + 1;
            }
        }
        try {
            Path parsed = Paths.get(trimmed);
            for (Path part : parsed) {
                if ("..".equals(part.toString())) {
                    throw new IllegalArgumentException(optionName + " path must not contain '..' traversal: " + trimmed);
                }
            }
            return parsed.toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid " + optionName + " path '" + trimmed + "': " + e.getMessage(), e);
        }
    }

    static String validateClotPaths(String clotProp) {
        if (clotProp == null || clotProp.trim().isEmpty()) {
            return clotProp;
        }
        String sep = File.pathSeparator;
        int len = clotProp.length();
        for (int i = 0, j; i <= len; i = j + sep.length()) {
            j = clotProp.indexOf(sep, i);
            if (j < 0) {
                j = len;
            }
            String seg = clotProp.substring(i, j).trim();
            if (!seg.isEmpty()) {
                resolveSafePath(seg, "marrow.clot");
            }
        }
        return clotProp;
    }

    private static Path resolveGameDir(Map<String, String> parsedArgs) {
        String raw = option("marrow.gamedir", parsedArgs, "gamedir");
        if (raw == null || raw.isEmpty()) {
            raw = System.getProperty("user.dir", ".");
            return Paths.get(raw).toAbsolutePath().normalize();
        }
        return resolveSafePath(raw, "marrow.gamedir");
    }

    static Map<String, String> parseAgentArgs(String args) {
        if (args == null || args.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> out = new HashMap<String, String>();
        String[] parts = args.split(",");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            if (eq > 0 && eq < part.length() - 1) {
                out.put(part.substring(0, eq).trim().toLowerCase(Locale.ROOT), part.substring(eq + 1).trim());
            } else {
                out.put(part.toLowerCase(Locale.ROOT), "true");
            }
        }
        return out;
    }

    static String option(String propName, Map<String, String> parsedArgs, String argKey) {
        String prop = System.getProperty(propName);
        if (prop != null && !prop.trim().isEmpty()) {
            return prop.trim();
        }
        if (parsedArgs != null && argKey != null) {
            String v = parsedArgs.get(argKey);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    static boolean boolOption(String propName, Map<String, String> parsedArgs, String argKey) {
        String raw = option(propName, parsedArgs, argKey);
        return "true".equalsIgnoreCase(raw) || "1".equals(raw);
    }

    /**
     * Parses a Minecraft version string ({@code "1.7.10"}, {@code "1.21.1"}, {@code "26.1.2"},
     * generic {@code major.minor.patch}, or packed integer code) into its packed {@code HostAbi.MC_*} integer.
     */
    public static int parseMcVersion(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return HostAbi.MC_26_4_1;
        }
        String s = raw.trim();
        if ("1.7.10".equals(s)) {
            return HostAbi.MC_1_7_10;
        }
        if ("1.21.1".equals(s)) {
            return HostAbi.MC_1_21_1;
        }
        if ("26.1.2".equals(s)) {
            return HostAbi.MC_26_1_2;
        }
        if ("26.4.1".equals(s)) {
            return HostAbi.MC_26_4_1;
        }
        String[] dots = s.split("\\.");
        if (dots.length == 2 || dots.length == 3) {
            try {
                int major = Integer.parseInt(dots[0]);
                int minor = Integer.parseInt(dots[1]);
                int patch = dots.length == 3 ? Integer.parseInt(dots[2]) : 0;
                if (major >= 0 && major <= 200000 && minor >= 0 && minor < 100 && patch >= 0 && patch < 100) {
                    return major * 10000 + minor * 100 + patch;
                }
            } catch (NumberFormatException ignoredForFallback) {
                throw new IllegalArgumentException("Invalid Minecraft version string: " + raw, ignoredForFallback);
            }
        }
        try {
            int code = Integer.parseInt(s);
            if (code > 0) {
                return code;
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid Minecraft version string: " + raw, e);
        }
        throw new IllegalArgumentException("Invalid Minecraft version string: " + raw);
    }

    /** Formats a packed version code the way {@link #parseMcVersion} reads it ({@code 260102} is {@code "26.1.2"}). */
    static String formatMcVersion(int mcCode) {
        String majorMinor = (mcCode / 10000) + "." + (mcCode / 100 % 100);
        int patch = mcCode % 100;
        return patch == 0 ? majorMinor : majorMinor + "." + patch;
    }

    static String nativeLibraryFileName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "marrow.dll";
        }
        if (os.contains("mac")) {
            return "libmarrow.dylib";
        }
        return "libmarrow.so";
    }

    static Path findNativeLibrary(String explicitProp, Path agentDir, Path gameDir) {
        if (explicitProp != null && !explicitProp.trim().isEmpty()) {
            Path p = resolveSafePath(explicitProp, "marrow.dll");
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("Explicit -Dmarrow.dll not found: " + p);
            }
            return p;
        }
        String name = nativeLibraryFileName();
        Path[] candidates = {
            agentDir != null ? agentDir.resolve(name) : null,
            gameDir.resolve(".marrow").resolve(name),
            gameDir.resolve(name)
        };
        for (int i = 0; i < candidates.length; i++) {
            Path c = candidates[i];
            if (c != null && Files.isRegularFile(c)) {
                return c.toAbsolutePath();
            }
        }
        return null;
    }

    static boolean isExcludedClass(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return true;
        }
        for (int i = 0; i < EXCLUDED_PREFIXES.length; i++) {
            if (internalName.startsWith(EXCLUDED_PREFIXES[i])) {
                return true;
            }
        }
        return false;
    }

/**
     * Lightweight {@link ClassFileTransformer} applying headless GLFW and {@code KeyMapping} hooks
     * via JDK 25 {@link ClassFileHooker}.
     */
    public static final class CoreClassTransformer implements ClassFileTransformer {
        private final boolean headless;
        private final boolean dedicatedServer;
        private final HostDiagRing diag;
        private final AtomicLong transformedCount = new AtomicLong();
        private final AtomicLong skippedCount = new AtomicLong();
        private final AtomicLong errorCount = new AtomicLong();

        public CoreClassTransformer(boolean headless, boolean dedicatedServer, HostDiagRing diag) {
            this.headless = headless;
            this.dedicatedServer = dedicatedServer;
            this.diag = Objects.requireNonNull(diag, "diag");
        }

        public boolean isHeadless() { return headless; }
        public boolean isDedicatedServer() { return dedicatedServer; }
        public long transformedCount() { return transformedCount.get(); }
        public long skippedCount() { return skippedCount.get(); }
        public long errorCount() { return errorCount.get(); }

        public boolean mayTransformClass(String internalName) {
            return !isExcludedClass(internalName) && headless && GLFW_INTERNAL_NAME.equals(internalName);
        }

        @Override
        public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer
        ) {
            if (className == null || classfileBuffer == null || isExcludedClass(className)) {
                return null;
            }
            if (headless && GLFW_INTERNAL_NAME.equals(className)) {
                try {
                    byte[] patched = patchHeadlessGlfw(classfileBuffer);
                    if (patched == null) {
                        skippedCount.incrementAndGet();
                        return null;
                    }
                    transformedCount.incrementAndGet();
                    return patched;
                } catch (Throwable t) {
                    errorCount.incrementAndGet();
                    diag.error("TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                    if (t instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    return null;
                }
            }
            return null;
        }
    }
    /**
     * Post-bootstrap agent installer. Only loaded via reflection after {@code marrow-bridge-core.jar}
     * has been appended to the bootstrap classloader search path.
     */
    public static final class Boot {
        private static volatile HostCoreRuntime activeRuntime;
        private static volatile CoreClassTransformer activeTransformer;
        private static volatile ClassFileTransformer activeAdapterTransformer;
        private static volatile ClassFileTransformer activeDefaultAttributesTransformer;
        private static volatile com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper activeDefaultAttributesWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper activePreviousDefaultAttributesWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper activeCustomPayloadCodecMapWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper activePreviousCustomPayloadCodecMapWrapper;
        private static volatile com.marrow.bridge.MarrowBridge.KeybindHook activeKeybindHook;
        private static volatile com.marrow.bridge.MarrowBridge.KeybindHook activePreviousKeybindHook;
        private static volatile Object activeAdapter;
        private static volatile Runnable activeShutdownTask;
        private static volatile Thread activeShutdownHook;
        private static volatile Instrumentation activeInstrumentation;

        private Boot() {}

        /** Returns the installed runtime, or {@code null} if {@link #install} has not run. */
        public static HostCoreRuntime activeRuntime() {
            return activeRuntime;
        }

        /** Returns the installed classfile transformer, or {@code null} if {@link #install} has not run. */
        public static CoreClassTransformer activeTransformer() {
            return activeTransformer;
        }

        /** Returns the version-specific adapter transformer, or {@code null} when none is active. */
        public static ClassFileTransformer activeAdapterTransformer() {
            return activeAdapterTransformer;
        }

        /** Returns the eager {@code DefaultAttributes} transformer, or {@code null} when none is active. */
        public static ClassFileTransformer activeDefaultAttributesTransformer() {
            return activeDefaultAttributesTransformer;
        }

        /** Returns the active version-specific Minecraft adapter, or {@code null} when using the base bridge adapter. */
        public static Object activeAdapter() {
            return activeAdapter;
        }

        /** Installs {@link HostCoreRuntime}, wires {@code MarrowBridge}, and registers {@link CoreClassTransformer}. */
        public static synchronized HostCoreRuntime install(
            Instrumentation inst, String args, Path agentJar, Path gameDir
        ) throws IOException {
            return install(inst, args, agentJar, gameDir, NativeBackend.create());
        }

        static synchronized HostCoreRuntime install(
            Instrumentation inst, String args, Path agentJar, Path gameDir, NativeBackend backend
        ) throws IOException {
            Objects.requireNonNull(backend, "backend");
            long premainNs = premainNanoTime();
            Map<String, String> parsedArgs = parseAgentArgs(args);
            int mcVersion = parseMcVersion(option("marrow.mc", parsedArgs, "mc"));
            boolean headless = boolOption("marrow.headless", parsedArgs, "headless");
            boolean agent = boolOption("marrow.agent", parsedArgs, "agent");
            boolean server = boolOption("marrow.server", parsedArgs, "server");

            HostCoreRuntime runtime = new HostCoreRuntime(backend, gameDir, mcVersion, headless, agent, server);
            boolean installed = false;
            ClassFileTransformer registeredAdapterTx = null;
            CoreClassTransformer registeredCoreTx = null;
            ClassFileTransformer registeredDefaultAttrsTx = null;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installedDefaultAttrsWrapper = null;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previousDefaultAttrsWrapper = null;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installedCodecMapWrapper = null;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previousCodecMapWrapper = null;
            com.marrow.bridge.MarrowBridge.KeybindHook installedKeybindHook = null;
            com.marrow.bridge.MarrowBridge.KeybindHook previousKeybindHook = null;
            Runnable adapterCleanup = null;
            try {
            String strictProp = option("marrow.abi.strict", parsedArgs, "abi_strict");
            boolean strictAbi = strictProp == null
                || (!"false".equalsIgnoreCase(strictProp) && !"0".equals(strictProp));
            runtime.setStrictSchemaHash(strictAbi);

            Path agentDir = agentJar != null ? agentJar.getParent() : null;
            String dllProp = option("marrow.dll", parsedArgs, "dll");
            Path dll = findNativeLibrary(dllProp, agentDir, gameDir);
            if (dll != null) {
                if (!backend.bind(dll.toString())) {
                    String msg = "Failed to bind native library: " + dll + " via " + backend.backendName();
                    runtime.diagnostics().error("NATIVE_BIND_FAIL", msg);
                    throw new IllegalStateException(msg);
                }
                runtime.verifyNativeAbi();
                runtime.forwardSystemProperties();
            } else {
                runtime.diagnostics().info(
                    "NATIVE_LIB_ABSENT",
                    "Native library " + nativeLibraryFileName() + " not found; running in Java-only mode"
                );
                runtime.forwardSystemProperties();
            }

            String clotProp = validateClotPaths(option("marrow.clot", parsedArgs, "clot"));
            runtime.mountClots(clotProp);

            runtime.ensureContentLoaded();

            final HostCoreRuntime rtRef = runtime;
            CoreClassTransformer transformer = new CoreClassTransformer(headless, server, runtime.diagnostics());

            ClassFileTransformer adapterTransformer = null;
            Object adapter = null;

            if (mcVersion == HostAbi.MC_26_4_1) {
                final boolean ded = server;
                // Load the hook table before the transformer can intercept its class definition.
                final java.util.Set<String> targets264 = Mc264Hooks.targetClasses(ded);
                final HostDiagRing diag264 = runtime.diagnostics();
                final ClassFileTransformer tx264 = new ClassFileTransformer() {
                    @Override
                    public byte[] transform(
                        ClassLoader loader,
                        String className,
                        Class<?> classBeingRedefined,
                        java.security.ProtectionDomain pd,
                        byte[] classfileBuffer
                    ) {
                        if (className == null || classfileBuffer == null || !targets264.contains(className)) {
                            return null;
                        }
                        try {
                            java.lang.classfile.ClassHierarchyResolver resolver =
                                ClassFileHooker.offlineResolver(ClassFileHooker.resolverFor(loader));
                            return Mc264Hooks.patchClass(className, classfileBuffer, ded, resolver);
                        } catch (Throwable t) {
                            diag264.error("MC264_TRANSFORM_ERROR", "Failed transforming " + className + ": " + t);
                            if (t instanceof VirtualMachineError vme) {
                                throw vme;
                            }
                            return null;
                        }
                    }
                };
                adapterTransformer = tx264;
                inst.addTransformer(tx264, false);
                registeredAdapterTx = tx264;
                inst.addTransformer(transformer, false);
                registeredCoreTx = transformer;
                Object ad264 = null;
                try {
                    Class<?> adCls = Class.forName(
                        "com.marrow.mc264.Mc264Adapter", true, HostCoreAgent.class.getClassLoader());
                    ad264 = adCls.getConstructor(HostCoreRuntime.class).newInstance(runtime);
                    adCls.getMethod("install").invoke(ad264);
                    final Object installedAd = ad264;
                    final java.lang.reflect.Method uninstallFn = adCls.getMethod("uninstall");
                    adapterCleanup = () -> {
                        try {
                            uninstallFn.invoke(installedAd);
                        } catch (ReflectiveOperationException e) {
                            diag264.warn("MC264_UNINSTALL_FAIL", "Mc264Adapter.uninstall failed: " + e);
                        }
                    };
                } catch (ClassNotFoundException e) {
                    throw new IllegalStateException(
                        "Minecraft 26.4.1 requires com.marrow.mc264.Mc264Adapter (rebuild host with MARROW_MC264_CP set)", e);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Failed to initialize Mc264Adapter", e);
                }
                String osName = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
                boolean wantMetal = !ded && osName.contains("mac")
                    && !"false".equalsIgnoreCase(System.getProperty("marrow.metal"))
                    && (Boolean.getBoolean("marrow.metal") || System.getProperty("marrow.metal.dylib") != null);
                if (wantMetal) {
                    try {
                        Class<?> mba = Class.forName("com.marrow.mc264.metal.MetalBackendAgent");
                        mba.getMethod("premain", String.class, Instrumentation.class).invoke(null, null, inst);
                        diag264.info("MC264_METAL_READY", "Registered native MetalBackendAgent (no fallback)");
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Failed to register MetalBackendAgent on macOS", e);
                    }
                }
                runtime.installIntoBridge();
                adapter = ad264;
                diag264.info(
                    "MC264_PLAN_READY",
                    "Registered 26.4.1 ClassFileHooker plan: classes="
                        + targets264.size() + " server=" + ded
                );
            } else {
                inst.addTransformer(transformer, false);
                registeredCoreTx = transformer;
                runtime.installIntoBridge();
            }

            if (server) {
                runtime.ensureServerInitialized();
            }

            final Runnable cleanupRef = adapterCleanup;
            final AtomicBoolean cleaned = new AtomicBoolean();
            final Runnable shutdownTask = new Runnable() {
                @Override
                public void run() {
                    if (!cleaned.compareAndSet(false, true)) {
                        return;
                    }
                    if (cleanupRef != null) {
                        try {
                            cleanupRef.run();
                        } catch (Throwable t) {
                            System.err.println("[Marrow] Adapter shutdown cleanup failed: " + t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        }
                    }
                    try {
                        rtRef.shutdown();
                    } catch (Throwable t) {
                        System.err.println("[Marrow] Shutdown hook failed: " + t);
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                    }
                }
            };

            activeRuntime = runtime;
            activeTransformer = transformer;
            activeAdapterTransformer = adapterTransformer;
            activeDefaultAttributesTransformer = registeredDefaultAttrsTx;
            activeDefaultAttributesWrapper = installedDefaultAttrsWrapper;
            activePreviousDefaultAttributesWrapper = previousDefaultAttrsWrapper;
            activeCustomPayloadCodecMapWrapper = installedCodecMapWrapper;
            activePreviousCustomPayloadCodecMapWrapper = previousCodecMapWrapper;
            activeKeybindHook = installedKeybindHook;
            activePreviousKeybindHook = previousKeybindHook;
            activeAdapter = adapter;
            activeShutdownTask = shutdownTask;
            activeInstrumentation = inst;

            Thread shutdownHook = new Thread(new Runnable() {
                @Override
                public void run() {
                    shutdownTask.run();
                    clearActiveIfMatching(rtRef);
                }
            }, "marrow-hostcore-shutdown");
            try {
                Runtime.getRuntime().addShutdownHook(shutdownHook);
                activeShutdownHook = shutdownHook;
            } catch (IllegalStateException shutdownInProgress) {
                activeShutdownHook = null;
                System.err.println("[Marrow] JVM shutdown in progress; skipped registering hook: " + shutdownInProgress);
            }

            installed = true;
            return runtime;
            } finally {
                if (!installed) {
                    clearActiveIfMatching(runtime);
                    removeTransformerSafely(inst, registeredAdapterTx);
                    removeTransformerSafely(inst, registeredCoreTx);
                    removeTransformerSafely(inst, registeredDefaultAttrsTx);
                    restoreDefaultAttributesWrapperIfOwned(
                        installedDefaultAttrsWrapper, previousDefaultAttrsWrapper
                    );
                    restoreCustomPayloadCodecMapWrapperIfOwned(
                        installedCodecMapWrapper, previousCodecMapWrapper
                    );
                    restoreKeybindHookIfOwned(installedKeybindHook, previousKeybindHook);
                    if (adapterCleanup != null) {
                        try {
                            adapterCleanup.run();
                        } catch (Throwable t) {
                            System.err.println("[Marrow] Adapter cleanup after failed install threw: " + t);
                            if (t instanceof VirtualMachineError) {
                                throw (VirtualMachineError) t;
                            }
                        }
                    }
                    try {
                        runtime.shutdown();
                    } catch (Throwable t) {
                        System.err.println("[Marrow] Runtime shutdown after failed install threw: " + t);
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                    }
                }
            }
        }

        private static void restoreDefaultAttributesWrapperIfOwned(
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installed,
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.defaultAttributesWrapper == installed) {
                // Defer the wrapper write while any deferred entity registration is in flight.
                com.marrow.bridge.MarrowBridge.setDefaultAttributesWrapper(previous);
            }
        }

        private static void restoreKeybindHookIfOwned(
            com.marrow.bridge.MarrowBridge.KeybindHook installed,
            com.marrow.bridge.MarrowBridge.KeybindHook previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.keybindHook == installed) {
                com.marrow.bridge.MarrowBridge.setKeybindHook(previous);
            }
        }

        private static void restoreCustomPayloadCodecMapWrapperIfOwned(
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installed,
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previous
        ) {
            if (installed != null
                    && installed != previous
                    && com.marrow.bridge.MarrowBridge.customPayloadCodecMapWrapper == installed) {
                com.marrow.bridge.MarrowBridge.setCustomPayloadCodecMapWrapper(previous);
            }
        }

        private static void removeTransformerSafely(Instrumentation inst, ClassFileTransformer tx) {
            if (inst == null || tx == null) {
                return;
            }
            try {
                inst.removeTransformer(tx);
            } catch (Throwable t) {
                System.err.println("[Marrow] Removing transformer after failed install threw: " + t);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }

        private static void detachOwnedCallbacks(Object adapter) {
            if (adapter == null) {
                return;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.dispatcher, adapter)) {
                com.marrow.bridge.MarrowBridge.dispatcher = null;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.extraDispatcher, adapter)) {
                com.marrow.bridge.MarrowBridge.setExtraDispatcher(null);
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.bridge26, adapter)) {
                com.marrow.bridge.MarrowBridge.setBridge26(null);
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.hooks17, adapter)) {
                com.marrow.bridge.MarrowBridge.hooks17 = null;
            }
            if (isOwnedByAdapter(com.marrow.bridge.MarrowBridge.errorSink, adapter)) {
                com.marrow.bridge.MarrowBridge.errorSink = null;
            }
            com.marrow.bridge.MarrowBridge.ChunkEntityHook21 chunkHook =
                com.marrow.bridge.MarrowBridge.chunkEntityHook21;
            if (isOwnedByAdapter(chunkHook, adapter)) {
                com.marrow.bridge.MarrowBridge.clearChunkEntityHook21If(chunkHook);
            }
        }

        private static Object readStaticField(Class<?> owner, String name) {
            try {
                Field f = owner.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(null);
            } catch (ReflectiveOperationException e) {
                System.err.println("[Marrow] Failed reading " + owner.getSimpleName() + "." + name + ": " + e);
                return null;
            }
        }

        private static boolean isOwnedByAdapter(Object callback, Object adapter) {
            if (callback == null || adapter == null) {
                return false;
            }
            if (callback == adapter) {
                return true;
            }
            Class<?> cbClass = callback.getClass();
            if (cbClass.getEnclosingClass() != adapter.getClass()) {
                return false;
            }
            try {
                Field outer = cbClass.getDeclaredField("this$0");
                outer.setAccessible(true);
                return outer.get(callback) == adapter;
            } catch (ReflectiveOperationException e) {
                System.err.println("[Marrow] Failed inspecting callback owner for " + cbClass.getName() + ": " + e);
                return false;
            }
        }

        private static synchronized void clearActiveIfMatching(HostCoreRuntime target) {
            if (activeRuntime == target) {
                activeRuntime = null;
                activeTransformer = null;
                activeAdapterTransformer = null;
                activeDefaultAttributesTransformer = null;
                activeDefaultAttributesWrapper = null;
                activePreviousDefaultAttributesWrapper = null;
                activeCustomPayloadCodecMapWrapper = null;
                activePreviousCustomPayloadCodecMapWrapper = null;
                activeKeybindHook = null;
                activePreviousKeybindHook = null;
                activeAdapter = null;
                activeShutdownTask = null;
                activeShutdownHook = null;
                activeInstrumentation = null;
            }
        }

        /** Shuts down the active runtime, uninstalls the active adapter, and clears static state (idempotent). */
        public static synchronized void shutdown() {
            Runnable task = activeShutdownTask;
            Thread hook = activeShutdownHook;
            Instrumentation inst = activeInstrumentation;
            ClassFileTransformer adapterTx = activeAdapterTransformer;
            CoreClassTransformer coreTx = activeTransformer;
            ClassFileTransformer defaultAttrsTx = activeDefaultAttributesTransformer;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper installedWrapper =
                activeDefaultAttributesWrapper;
            com.marrow.bridge.MarrowBridge.DefaultAttributesWrapper previousWrapper =
                activePreviousDefaultAttributesWrapper;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper installedCodecWrapper =
                activeCustomPayloadCodecMapWrapper;
            com.marrow.bridge.MarrowBridge.CustomPayloadCodecMapWrapper previousCodecWrapper =
                activePreviousCustomPayloadCodecMapWrapper;
            com.marrow.bridge.MarrowBridge.KeybindHook installedKbHook = activeKeybindHook;
            com.marrow.bridge.MarrowBridge.KeybindHook previousKbHook = activePreviousKeybindHook;
            activeRuntime = null;
            activeTransformer = null;
            activeAdapterTransformer = null;
            activeDefaultAttributesTransformer = null;
            activeDefaultAttributesWrapper = null;
            activePreviousDefaultAttributesWrapper = null;
            activeCustomPayloadCodecMapWrapper = null;
            activePreviousCustomPayloadCodecMapWrapper = null;
            activeKeybindHook = null;
            activePreviousKeybindHook = null;
            activeAdapter = null;
            activeShutdownTask = null;
            activeShutdownHook = null;
            activeInstrumentation = null;
            if (hook != null) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shutdownInProgress) {
                    System.err.println("[Marrow] Shutdown in progress while removing hook: " + shutdownInProgress);
                }
            }
            if (inst != null) {
                if (adapterTx != null) {
                    inst.removeTransformer(adapterTx);
                }
                if (coreTx != null) {
                    inst.removeTransformer(coreTx);
                }
                if (defaultAttrsTx != null) {
                    inst.removeTransformer(defaultAttrsTx);
                }
            }
            restoreDefaultAttributesWrapperIfOwned(installedWrapper, previousWrapper);
            restoreCustomPayloadCodecMapWrapperIfOwned(installedCodecWrapper, previousCodecWrapper);
            restoreKeybindHookIfOwned(installedKbHook, previousKbHook);
            if (task != null) {
                task.run();
            }
        }

        /** Executes a fast standalone smoke check without requiring a live JVM agent or native library. */
        public static String runSelfTest() {
            Path gameDir = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath();
            int mcVersion = parseMcVersion(System.getProperty("marrow.mc"));
            NativeBackend backend = NativeBackend.create();
            HostCoreRuntime rt = new HostCoreRuntime(backend, gameDir, mcVersion, true, false, false);
            try {
                // Verify 4096-byte HostFrame header and SPSC ring round-trip.
                if (rt.hostFrame().byteSize() != HostAbi.HOST_FRAME_BYTES) {
                    throw new IllegalStateException("Unexpected HostFrame size: " + rt.hostFrame().byteSize());
                }
                if (rt.hostFrame().getInt(HostAbi.HF_MAGIC) != HostAbi.FRAME_MAGIC) {
                    throw new IllegalStateException("HostFrame magic mismatch");
                }
                byte[] ping = new byte[] { 1, 2, 3, 4 };
                if (!rt.rings().clientEvent.tryPush(ping)) {
                    throw new IllegalStateException("DualSpscRing tryPush failed");
                }
                byte[] pong = rt.rings().clientEvent.tryPop();
                if (!Arrays.equals(ping, pong)) {
                    throw new IllegalStateException("DualSpscRing round-trip mismatch");
                }
                rt.diagnostics().info("SELF_TEST", "HostCoreAgent self-test passed");
                return rt.toStatusJson();
            } finally {
                rt.shutdown();
            }
        }
    }
}