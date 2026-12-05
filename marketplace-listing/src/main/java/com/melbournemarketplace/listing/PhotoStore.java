package com.melbournemarketplace.listing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Photo files on the shared volume: {@code tmp/} while an upload is processed, {@code p/} once
 * published. Both are on one filesystem so the move is an atomic rename. Directories are created
 * on first use, never at startup, so a mount problem fails uploads and not the whole service.
 */
@Component
class PhotoStore {
    private final Path root;

    PhotoStore(@Value("${marketplace.photos.dir}") Path root) { this.root = root; }

    Path root() { return root; }

    // Set explicitly, not left to the umask: nginx (another user) must read the files and must not write them.
    private static final FileAttribute<?> DIRECTORY = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x"));
    private static final FileAttribute<?> FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--"));

    Path tempFile(UUID id, boolean thumb) throws IOException {
        Files.createDirectories(root.resolve("tmp"), DIRECTORY);
        // CREATE_NEW: never write through an existing path.
        return Files.createFile(root.resolve("tmp").resolve(name(id, thumb)), FILE);
    }

    Path file(UUID id, boolean thumb) { return root.resolve("p").resolve(name(id, thumb)); }

    void publish(UUID id, Path tempImage, Path tempThumb) throws IOException {
        Files.createDirectories(root.resolve("p"), DIRECTORY);
        Files.move(tempImage, file(id, false), StandardCopyOption.ATOMIC_MOVE);
        Files.move(tempThumb, file(id, true), StandardCopyOption.ATOMIC_MOVE);
    }

    void delete(UUID id) throws IOException {
        Files.deleteIfExists(file(id, false));
        Files.deleteIfExists(file(id, true));
    }

    long usableSpace() throws IOException {
        Files.createDirectories(root, DIRECTORY);
        return Files.getFileStore(root).getUsableSpace();
    }

    private static String name(UUID id, boolean thumb) { return id + (thumb ? "-t.jpg" : ".jpg"); }
}
