/*
 * © SolarWinds Worldwide, LLC. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.solarwinds.opentelemetry.extensions.profiling;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.solarwinds.joboe.logging.LogSanitizer;
import com.solarwinds.joboe.logging.Logger;
import com.solarwinds.joboe.logging.LoggerFactory;
import io.opentelemetry.sdk.profiles.ProfileExporter;
import io.opentelemetry.sdk.profiles.data.ProfileData;
import io.opentelemetry.sdk.resources.Resource;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;

/**
 * Exports the JFR files saved into a directory, e.g. with {@code jcmd <pid> JFR.dump
 * filename=<directory>/profile.jfr}, then deletes them.
 *
 * <p>The files are parsed inside the application's JVM and exported as this service's data, so:
 *
 * <ul>
 *   <li>The directory must not exist, the agent owns it: it is created owner-only at start and
 *       deleted with its content at shutdown. An existing path is never read. On POSIX file systems
 *       it is also checked to be owned by the JVM's user and not writable by group or others once
 *       created.
 *   <li>Only regular files are considered; symbolic links are never followed.
 *   <li>A file is picked up once its size has not changed between two polls, then claimed by an
 *       atomic move into an owner-only {@value #PROCESSING_DIRECTORY} subdirectory, so it cannot be
 *       swapped between the checks and the parsing.
 *   <li>Files larger than the size limit, files that are not valid recordings and files whose
 *       export failed {@value #MAX_EXPORT_ATTEMPTS} times are moved back as {@code
 *       <name>.<timestamp>.failed}.
 * </ul>
 */
final class JfrDirectoryExporter {
  private static final Logger logger = LoggerFactory.getLogger();

  static final String FAILED_SUFFIX = ".failed";

  static final String PROCESSING_DIRECTORY = ".processing";

  static final int MAX_EXPORT_ATTEMPTS = 3;

  private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);

  private static final Set<PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rwx------");

  private static final AtomicLong claims = new AtomicLong();

  private final Path directory;

  private final Path processing;

  private final ProfileExporter exporter;

  private final Resource resource;

  private final Duration windowSize;

  private final Duration pollInterval;

  private final long maxFileSize;
  // only touched on the scheduler thread
  private final Map<Path, Long> sizes = new HashMap<>();

  private final Map<Path, Integer> exportAttempts = new HashMap<>();
  // whether this exporter created the directory, so it may remove it
  private volatile boolean created;

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          ContinuousProfiler.daemonThreads("jfr-directory-exporter"));

  JfrDirectoryExporter(
      Path directory,
      ProfileExporter exporter,
      Resource resource,
      Duration windowSize,
      Duration pollInterval,
      long maxFileSize) {
    this.directory = directory;
    this.processing = directory.resolve(PROCESSING_DIRECTORY);
    this.exporter = exporter;
    this.resource = resource;
    this.windowSize = windowSize;
    this.pollInterval = pollInterval;
    this.maxFileSize = maxFileSize;
  }

  /** Prepares and checks the directory, throwing if it is not safe to export from. */
  void start() throws IOException {
    prepare();
    long pollMillis = pollInterval.toMillis();
    scheduler.scheduleWithFixedDelay(this::poll, pollMillis, pollMillis, TimeUnit.MILLISECONDS);
    logger.info(
        String.format(
            "Exporting JFR files saved to %s, polling every %ds",
            LogSanitizer.sanitize(directory.toAbsolutePath().toString()),
            pollInterval.getSeconds()));
  }

  /**
   * Creates the directory, which must not exist: anything already there may have been prepared by
   * someone else. Creating it, rather than checking and then creating it, leaves no gap in which it
   * could appear.
   */
  void prepare() throws IOException {
    Path parent = directory.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }

    try {
      createOwnerOnly(directory);
    } catch (FileAlreadyExistsException e) {
      throw new IOException(
          name(directory)
              + " already exists. It must not exist, the agent creates it: remove it or configure"
              + " another path",
          e);
    }
    created = true;
    checkOwnedAndPrivate(directory);
    createOwnerOnly(processing);
    checkOwnedAndPrivate(processing);
  }

  /**
   * Stops polling and deletes the directory with everything in it: the agent owns it, and the next
   * start must be able to create it again. Files not exported yet are lost. If the directory cannot
   * be deleted, the next start refuses it until it is deleted manually or another path configured.
   */
  void shutdown() {
    scheduler.shutdownNow();
    try {
      scheduler.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }

    if (!created) {
      return;
    }

    try {
      deleteRecursively(directory);
    } catch (IOException e) {
      logger.warn(
          String.format(
              "Unable to delete %s. The JFR directory export will not start while it exists: delete"
                  + " it manually or configure another path",
              name(directory)),
          e);
    }
  }

  /** Symbolic links are deleted, never followed. */
  private static void deleteRecursively(Path root) throws IOException {
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path directory, @Nullable IOException error)
              throws IOException {
            if (error != null) {
              throw error;
            }
            Files.delete(directory);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  void poll() {
    for (Path claimed : new HashSet<>(exportAttempts.keySet())) {
      process(claimed);
    }

    Set<Path> present = new HashSet<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.jfr")) {
      for (Path file : files) {
        present.add(file);
        try {
          pollFile(file);
        } catch (Throwable e) {
          logger.warn("Unable to export JFR file " + name(file), e);
        }
      }
    } catch (Throwable e) {
      logger.warn("Unable to list the JFR files in " + name(directory), e);
    }
    sizes.keySet().retainAll(present);
  }

  private void pollFile(Path file) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);

    if (!attributes.isRegularFile()) {
      sizes.remove(file);
      return;
    }

    long size = attributes.size();
    Long previousSize = sizes.put(file, size);
    if (previousSize == null || previousSize != size || size == 0) {
      return;
    }

    sizes.remove(file);
    // the move renames a link rather than following it, so check again once claimed
    Path claimed = processing.resolve(claims.incrementAndGet() + "-" + file.getFileName());
    Files.move(file, claimed, StandardCopyOption.ATOMIC_MOVE);

    if (!Files.isRegularFile(claimed, NOFOLLOW_LINKS)) {
      logger.warn("Ignoring " + name(file) + ": not a regular file");
      Files.delete(claimed);
      return;
    }

    exportAttempts.put(claimed, 0);
    process(claimed);
  }

  private void process(Path claimed) {
    try {
      long size = Files.size(claimed);
      if (size > maxFileSize) {
        fail(
            claimed,
            String.format("%d bytes exceeds the limit of %d bytes", size, maxFileSize),
            null);
        return;
      }

      List<ProfileData> profiles;
      try {
        profiles = JfrProfileConverter.convertFile(claimed, windowSize, resource);
      } catch (Throwable e) {
        fail(claimed, "not a readable JFR recording", e);
        return;
      }

      if (JfrProfileConverter.export(exporter, profiles)) {
        exportAttempts.remove(claimed);
        Files.delete(claimed);

        logger.info(String.format("Exported %d profiles from %s", profiles.size(), name(claimed)));
        return;
      }

      int attempts = exportAttempts.merge(claimed, 1, Integer::sum);
      if (attempts >= MAX_EXPORT_ATTEMPTS) {
        fail(claimed, "export failed " + attempts + " times", null);

      } else {
        logger.warn("Unable to export the profiles of " + name(claimed) + ", will retry");
      }

    } catch (Throwable e) {
      logger.warn("Unable to export JFR file " + name(claimed), e);
      exportAttempts.remove(claimed);
    }
  }

  private void fail(Path claimed, String reason, @Nullable Throwable cause) throws IOException {
    exportAttempts.remove(claimed);
    Path failed =
        directory.resolve(claimed.getFileName() + "." + System.currentTimeMillis() + FAILED_SUFFIX);
    Files.move(claimed, failed);

    String message =
        "Not exporting " + name(claimed) + ": " + reason + ", moved to " + name(failed);
    if (cause != null) {
      logger.warn(message, cause);
    } else {
      logger.warn(message);
    }
  }

  /**
   * Fails with {@link FileAlreadyExistsException} if anything, even a link, exists at {@code path}.
   */
  private static void createOwnerOnly(Path path) throws IOException {
    Path parent = path.toAbsolutePath().getParent();
    if (parent != null
        && Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null) {
      Files.createDirectory(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
    } else {
      Files.createDirectory(path);
    }
  }

  /** On POSIX file systems, the directory must be the JVM user's and private to it. */
  private static void checkOwnedAndPrivate(Path path) throws IOException {
    PosixFileAttributeView view =
        Files.getFileAttributeView(path, PosixFileAttributeView.class, NOFOLLOW_LINKS);
    if (view == null) {
      logger.debug("Not a POSIX file system, not checking permissions of " + name(path));
      return;
    }

    PosixFileAttributes attributes = view.readAttributes();
    if (!attributes.isDirectory()) {
      throw new IOException(name(path) + " is not a directory");
    }

    // a file created now is owned by the JVM's user
    Path probe = Files.createTempFile(path, ".owner-", ".probe");
    try {
      if (!attributes.owner().equals(Files.getOwner(probe, NOFOLLOW_LINKS))) {
        throw new IOException(name(path) + " is not owned by the JVM's user");
      }
    } finally {
      Files.delete(probe);
    }

    Set<PosixFilePermission> permissions = attributes.permissions();
    if (permissions.contains(PosixFilePermission.GROUP_WRITE)
        || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
      throw new IOException(
          name(path)
              + " is writable by group or others ("
              + PosixFilePermissions.toString(permissions)
              + "), make it private with chmod go-w");
    }
  }

  private static String name(Path path) {
    return LogSanitizer.sanitize(String.valueOf(path));
  }
}
