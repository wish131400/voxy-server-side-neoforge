package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Deletes a proof folder of an earlier format once its replacement holds data. */
final class VoxyObsoleteCoverage {
    private static final Set<Path> ATTEMPTED = ConcurrentHashMap.newKeySet();
    private VoxyObsoleteCoverage() { }

    /** In the background, once per folder and game run; a failure is logged and not retried. */
    static void removeInBackground(Path folder) {
        if (!ATTEMPTED.add(folder) || Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        Thread worker = new Thread(() -> {
            try { remove(folder); }
            catch (IOException | RuntimeException failure) {
                VSSLogger.warn("Old VSS coverage folder was not fully removed: " + folder + " (" + failure + ")");
            }
        }, "VSS old coverage removal");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    /** Lists everything first: a link or special file anywhere inside leaves the folder untouched. */
    static void remove(Path folder) throws IOException {
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                // A Windows junction reports itself as a directory and as "other".
                return add(path, attributes.isDirectory() && !attributes.isOther());
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                return add(path, attributes.isRegularFile() && !path.equals(folder));
            }
            private FileVisitResult add(Path path, boolean plain) throws IOException {
                if (!plain) throw new IOException("not a plain file or folder: " + path);
                found.add(path);
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path path : found.reversed()) Files.delete(path);
    }
}
