package org.example.updater.mac;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.ProcessProperties;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.nativeimage.c.type.CTypeConversion.CCharPointerHolder;

/**
 * The native-image-only half of macOS bundle mode: {@code chdir} + {@code execv} into the bundled
 * JRE, so that {@code java} <em>becomes</em> the bundle's process (right Dock icon, and the TCC
 * mic/camera prompts name Recita rather than "java").
 *
 * <p>Written in Java rather than Kotlin because {@code @CFunction} needs a plain
 * {@code static native} method. The GraalVM SDK is a {@code compileOnly} dependency: native-image
 * supplies it at build time, and on a plain JVM (tests) none of these classes is ever loaded,
 * because every Kotlin caller first checks that it is running inside a native image.
 *
 * <p>The libc bindings live in {@link Libc}, which is {@code @Platforms(DARWIN)} and only reached
 * behind {@code Platform.includedIn(DARWIN)}: native-image folds that to a constant, so on Windows
 * and Linux images the bindings are dead code and never linked.
 */
public final class MacExec {
    private MacExec() {
    }

    /** The absolute path of the running native executable, or null outside a native image. */
    public static String executableName() {
        if (!ImageInfo.inImageRuntimeCode()) {
            return null;
        }
        return ProcessProperties.getExecutableName();
    }

    /**
     * {@code chdir(workingDir)} then {@code execv(argv[0], argv)}. On success this never returns.
     * It returns only on failure, with a description, so the caller can fall back to a child
     * process.
     */
    public static String exec(String workingDir, String[] argv) {
        if (!ImageInfo.inImageRuntimeCode()) {
            return "not running in a native image";
        }
        if (!Platform.includedIn(Platform.DARWIN.class)) {
            return "not a macOS image";
        }
        if (argv.length == 0) {
            return "empty command";
        }
        return Libc.chdirAndExec(workingDir, argv);
    }
}

@Platforms(Platform.DARWIN.class)
final class Libc {
    /** Every Darwin target native-image supports (arm64, x86_64) is LP64. */
    private static final int POINTER_SIZE = 8;

    private Libc() {
    }

    @CFunction("chdir")
    static native int chdir(CCharPointer path);

    @CFunction("execv")
    static native int execv(CCharPointer path, CCharPointerPointer argv);

    static String chdirAndExec(String workingDir, String[] argv) {
        try (CCharPointerHolder dir = CTypeConversion.toCString(workingDir)) {
            if (chdir(dir.get()) != 0) {
                return "chdir(" + workingDir + ") failed";
            }
        }
        CCharPointerHolder[] holders = new CCharPointerHolder[argv.length];
        CCharPointerPointer cArgv = UnmanagedMemory.calloc((argv.length + 1) * POINTER_SIZE);
        try {
            for (int i = 0; i < argv.length; i++) {
                holders[i] = CTypeConversion.toCString(argv[i]);
                cArgv.write(i, holders[i].get());
            }
            // calloc already zeroed the terminating NULL entry at argv[length].
            int result = execv(holders[0].get(), cArgv);
            return "execv(" + argv[0] + ") returned " + result;
        } finally {
            for (CCharPointerHolder holder : holders) {
                if (holder != null) {
                    holder.close();
                }
            }
            UnmanagedMemory.free(cArgv);
        }
    }
}
