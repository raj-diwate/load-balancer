package io.github.raj_diwate.lb.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * Watches the config file and calls {@code onChange} when its content changes.
 *
 * <ul>
 *   <li><b>Watch the directory, not the file:</b> editors often save by writing a temp file and
 *       renaming it over the original, and Kubernetes ConfigMaps update by swapping a symlink.
 *       Both replace the file, which a watch on the file itself would miss.</li>
 *   <li><b>Debounce:</b> one save can fire several events (truncate, write, rename). Wait until
 *       the directory has been quiet for a moment, then read once.</li>
 *   <li><b>Content hash:</b> only react when the bytes actually changed (touch, metadata
 *       changes and duplicate events are ignored).</li>
 * </ul>
 * Note: on macOS the JDK's WatchService polls (every ~2-10 s), so reloads are slower there;
 * {@code POST /admin/reload} is always immediate.
 */
public final class ConfigWatcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ConfigWatcher.class);
    private static final long DEBOUNCE_MS = 300;

    private final Path file;
    private final Runnable onChange;
    private final WatchService watcher;
    private final Thread thread;
    private volatile byte[] lastHash;

    public ConfigWatcher(Path file, Runnable onChange) throws IOException {
        this.file = file.toAbsolutePath();
        this.onChange = onChange;
        this.watcher = this.file.getFileSystem().newWatchService();
        this.file.getParent().register(watcher, StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
        this.lastHash = hash();
        this.thread = Thread.ofPlatform().name("config-watcher").daemon(true).unstarted(this::run);
    }

    public void start() {
        thread.start();
        log.info("Watching {} for changes", file);
    }

    private void run() {
        try {
            while (true) {
                WatchKey key = watcher.take();      // block until something happens in the directory
                drain(key);
                WatchKey more;                      // debounce: keep absorbing events until quiet
                while ((more = watcher.poll(DEBOUNCE_MS, TimeUnit.MILLISECONDS)) != null) {
                    drain(more);
                }
                byte[] h = hash();
                if (h != null && !Arrays.equals(h, lastHash)) {
                    lastHash = h;
                    try {
                        onChange.run();
                    } catch (RuntimeException e) {
                        log.error("Config reload callback failed", e);
                    }
                }
            }
        } catch (ClosedWatchServiceException | InterruptedException e) {
            log.debug("Config watcher stopped");
        }
    }

    private static void drain(WatchKey key) {
        key.pollEvents();
        key.reset();
    }

    /** SHA-256 of the file, or null if it can't be read right now (mid-rename, deleted). */
    private byte[] hash() {
        try {
            return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        } catch (IOException e) {
            return null;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        try {
            watcher.close(); // unblocks take() with ClosedWatchServiceException
        } catch (IOException ignored) {
            // shutting down anyway
        }
    }
}
