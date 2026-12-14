package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Environment;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Stores the server's original image bytes so thumbnails and full-size covers can reuse them. */
final class CoverCache {
    static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;
    private static final long MAX_ARCHIVE_BYTES = 32L * 1024 * 1024 * 1024;
    private static final String DIRECTORY = "cover-images-v1";
    private static final String ARCHIVE_HEADER = "musiccloud-cover-cache-v1";
    private static final Pattern FILENAME = Pattern.compile("[a-f0-9]{64}\\.cover");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final Context context;
    private final SharedPreferences preferences;
    private final ReentrantLock operation = new ReentrantLock();
    private volatile File externalBase;
    private volatile int generation;

    CoverCache(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences("cover_cache", Context.MODE_PRIVATE);
        String external = preferences.getString("external_directory", "");
        externalBase = external.isEmpty() ? null : new File(external);
    }

    int generation() { return generation; }
    boolean usesCard() { return externalBase != null; }
    boolean locationAvailable() { return externalBase == null || writableCard(externalBase); }

    private File availableCard() {
        for (File file : context.getExternalFilesDirs(null)) {
            if (file != null && writableCard(file)) return file;
        }
        return null;
    }

    private static boolean writableCard(File file) {
        return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(file))
                && Environment.isExternalStorageRemovable(file);
    }

    private File directory() {
        File external = externalBase;
        return new File(external == null ? context.getFilesDir() : external, DIRECTORY);
    }

    byte[] read(Uri uri) {
        if (!PlaybackTransport.isArtworkUri(uri)) return null;
        File file = new File(directory(), filename(uri));
        long size = file.length();
        if (size <= 0 || size > MAX_IMAGE_BYTES) return null;
        try (InputStream input = Files.newInputStream(file.toPath())) {
            return readImageBytes(input);
        } catch (IOException ignored) {
            return null;
        }
    }

    Summary summary() throws IOException {
        File directory = directory();
        if (!locationAvailable()) throw new IOException("外置 SD 卡未连接或不可写。");
        File[] files = images(directory);
        long bytes = 0;
        for (File file : files) bytes += file.length();
        return new Summary(files.length, bytes);
    }

    void chooseStorage(boolean card) throws IOException {
        begin();
        try {
            File newBase = card ? availableCard() : null;
            if (card && newBase == null) throw new IOException("未检测到可用的外置 SD 卡。");
            File oldDirectory = directory();
            if (java.util.Objects.equals(externalBase, newBase)) return;
            File target = new File(card ? newBase : context.getFilesDir(), DIRECTORY);
            Files.createDirectories(target.toPath());
            File[] oldFiles = locationAvailable() ? images(oldDirectory) : new File[0];
            for (File source : oldFiles) {
                checkInterrupted();
                Path destination = target.toPath().resolve(source.getName());
                if (!Files.isRegularFile(destination)) install(target, destination, temp -> Files.copy(
                        source.toPath(), temp, StandardCopyOption.REPLACE_EXISTING));
            }
            if (!preferences.edit().putString("external_directory", card ? newBase.getAbsolutePath() : "").commit()) {
                throw new IOException("无法保存封面缓存位置。");
            }
            externalBase = newBase;
            for (File source : oldFiles) source.delete();
        } finally { operation.unlock(); }
    }

    Download download(List<MusicCatalog.Song> songs, ImageSource loader, BooleanSupplier stopped,
                      IntConsumer total, IntConsumer progress) throws Exception {
        begin();
        try {
            File root = writableDirectory();
            Set<Uri> unique = new LinkedHashSet<>();
            for (MusicCatalog.Song song : songs) {
                Uri uri = PlaybackTransport.artworkUri(song.cover());
                if (uri != null) unique.add(uri);
            }
            List<Uri> covers = new ArrayList<>(unique);
            total.accept(covers.size());
            if (covers.isEmpty()) return new Download(0, 0, 0);

            AtomicInteger next = new AtomicInteger();
            AtomicInteger finished = new AtomicInteger();
            AtomicBoolean failed = new AtomicBoolean();
            Callable<Download> worker = () -> {
                int added = 0, existing = 0, errors = 0;
                int index;
                while (!stopped.getAsBoolean() && !failed.get() && !Thread.currentThread().isInterrupted()
                        && (index = next.getAndIncrement()) < covers.size()) {
                    Uri uri = covers.get(index);
                    Path file = root.toPath().resolve(filename(uri));
                    if (Files.isRegularFile(file)) existing++;
                    else {
                        byte[] image;
                        try {
                            image = loader.load(uri);
                            validateImage(image);
                        } catch (IOException | IllegalArgumentException error) {
                            if (stopped.getAsBoolean()) break;
                            errors++;
                            progress.accept(finished.incrementAndGet());
                            continue;
                        }
                        if (stopped.getAsBoolean() || Thread.currentThread().isInterrupted() || failed.get()) break;
                        try {
                            install(root, file, temp -> Files.write(temp, image));
                            added++;
                        } catch (IOException error) {
                            failed.set(true);
                            throw error;
                        }
                    }
                    progress.accept(finished.incrementAndGet());
                }
                return new Download(added, existing, errors);
            };
            int concurrency = Math.min(4, covers.size());
            var workers = Executors.newFixedThreadPool(concurrency);
            try {
                Download result = new Download(0, 0, 0);
                for (var future : workers.invokeAll(java.util.Collections.nCopies(concurrency, worker))) {
                    Download count = future.get();
                    result = new Download(result.added + count.added, result.existing + count.existing, result.errors + count.errors);
                }
                return result;
            } catch (ExecutionException error) {
                if (error.getCause() instanceof IOException io) throw io;
                throw error;
            } finally {
                workers.shutdownNow();
                generation++;
            }
        } finally { operation.unlock(); }
    }

    int exportZip(OutputStream output) throws IOException {
        begin();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            File[] covers = images(writableDirectory());
            if (covers.length == 0) throw new IOException("当前没有可导出的封面。");
            if (covers.length > MAX_ENTRIES) throw new IOException("缓存文件过多，无法打包。");
            zip.setLevel(Deflater.BEST_SPEED);
            zip.putNextEntry(new ZipEntry(ARCHIVE_HEADER));
            new DataOutputStream(zip).writeInt(covers.length);
            zip.closeEntry();
            long total = 0;
            for (File cover : covers) {
                checkInterrupted();
                total += cover.length();
                if (total > MAX_ARCHIVE_BYTES) throw new IOException("封面压缩包超出大小限制。");
                zip.putNextEntry(new ZipEntry(cover.getName()));
                Files.copy(cover.toPath(), zip);
                zip.closeEntry();
            }
            return covers.length;
        } finally { operation.unlock(); }
    }

    Download importZip(InputStream input) throws IOException {
        begin();
        try (ZipInputStream zip = new ZipInputStream(input)) {
            File root = writableDirectory();
            ZipEntry header = zip.getNextEntry();
            if (header == null || !ARCHIVE_HEADER.equals(header.getName())) throw invalidArchive();
            int count = new DataInputStream(zip).readInt();
            if (count <= 0 || count > MAX_ENTRIES || zip.read() != -1) throw invalidArchive();
            File staging = Files.createTempDirectory(root.toPath(), "import-").toFile();
            try {
                Set<String> seen = new HashSet<>();
                long size = 0;
                int existing = 0;
                for (int index = 0; index < count; index++) {
                    checkInterrupted();
                    ZipEntry entry = zip.getNextEntry();
                    if (entry == null || !FILENAME.matcher(entry.getName()).matches() || !seen.add(entry.getName())) {
                        throw invalidArchive();
                    }
                    byte[] data = readImageBytes(zip);
                    validateImage(data);
                    size += data.length;
                    if (size > MAX_ARCHIVE_BYTES) throw new IOException("封面压缩包超出大小限制。");
                    if (new File(root, entry.getName()).isFile()) existing++;
                    else Files.write(staging.toPath().resolve(entry.getName()), data);
                }
                if (zip.getNextEntry() != null) throw invalidArchive();
                File[] covers = images(staging);
                for (File cover : covers) {
                    checkInterrupted();
                    Files.move(cover.toPath(), root.toPath().resolve(cover.getName()), StandardCopyOption.ATOMIC_MOVE);
                }
                return new Download(covers.length, existing, 0);
            } finally {
                for (File file : images(staging)) file.delete();
                staging.delete();
                generation++;
            }
        } finally { operation.unlock(); }
    }

    void clear() throws IOException {
        begin();
        try {
            for (File cover : images(writableDirectory())) Files.deleteIfExists(cover.toPath());
            generation++;
        } finally { operation.unlock(); }
    }

    private void begin() throws IOException {
        if (!operation.tryLock()) throw new IOException("封面缓存正在处理，请稍候。");
    }

    private File writableDirectory() throws IOException {
        if (!locationAvailable()) throw new IOException("外置 SD 卡未连接或不可写。");
        File directory = directory();
        Files.createDirectories(directory.toPath());
        return directory;
    }

    private static File[] images(File directory) throws IOException {
        if (!directory.exists()) return new File[0];
        File[] files = directory.listFiles(file -> file.isFile() && FILENAME.matcher(file.getName()).matches());
        if (files == null) throw new IOException("无法读取封面缓存目录。");
        return files;
    }

    private static void install(File root, Path file, FileWriter write) throws IOException {
        Path temp = Files.createTempFile(root.toPath(), "cover-", ".tmp");
        try {
            write.write(temp);
            checkInterrupted();
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    private static byte[] readImageBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[32 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) {
            checkInterrupted();
            if (output.size() + read > MAX_IMAGE_BYTES) throw new IOException("封面图片超过大小限制。");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static void validateImage(byte[] data) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("封面图片无法读取。");
    }

    private static String filename(Uri uri) {
        try {
            String identity = MusicCloudEndpoint.ORIGIN + uri.getEncodedPath()
                    + (uri.getEncodedQuery() == null ? "" : "?" + uri.getEncodedQuery());
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                hex[2 * i] = HEX[(bytes[i] & 0xff) >>> 4];
                hex[2 * i + 1] = HEX[bytes[i] & 0x0f];
            }
            return new String(hex) + ".cover";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static IOException invalidArchive() { return new IOException("请选择由 MusicCloud 导出的完整封面 ZIP 包。"); }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("封面缓存操作已停止。");
    }

    interface ImageSource { byte[] load(Uri uri) throws IOException; }
    private interface FileWriter { void write(Path target) throws IOException; }
    record Summary(int count, long bytes) { }
    record Download(int added, int existing, int errors) { }
}
