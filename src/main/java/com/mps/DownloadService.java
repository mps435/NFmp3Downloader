package com.mps;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class DownloadService {

    private static final Logger logger = LoggerFactory.getLogger(DownloadService.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();
    private static final ExecutorService advancedDownloadExecutor = Executors.newFixedThreadPool(4);

    private static final ConcurrentHashMap<String, AdvancedContext> advancedDownloadsMap = new ConcurrentHashMap<>();

    private static final Pattern progressPattern = Pattern
            .compile("\\[download\\]\\s+([0-9.]+)%\\s+of\\s+.*?\\s+at\\s+(.*?\\/s)");
    private static final Pattern playlistProgressPattern = Pattern
            .compile("\\[download\\] Downloading item (\\d+) of (\\d+)");
    private static final Pattern destinationFilePattern = Pattern
            .compile("\\[(?:download|ExtractAudio|Merger|ffmpeg)\\] Destination: (.*)");

    private static volatile Process currentProcess = null;
    private static final AtomicBoolean cancellationRequested = new AtomicBoolean(false);
    private static final AtomicReference<Path> currentTempDirRef = new AtomicReference<>(null);

    public static void cancelCurrentDownload() {
        cancellationRequested.set(true);
        Process processToKill = currentProcess;
        if (processToKill != null && processToKill.isAlive()) {
            logger.info("Attempting to cancel current download process tree...");
            killProcessTree(processToKill);
        } else {
            logger.warn("Cancellation requested, but no active process found.");
        }
    }

    private static void killProcessTree(Process process) {
        try {
            ProcessHandle handle = process.toHandle();
            logger.info("Killing process tree for PID {}", handle.pid());
            handle.descendants().forEach(child -> {
                logger.info("Killing child process PID {}", child.pid());
                child.destroyForcibly();
            });
            handle.destroyForcibly();
        } catch (Exception e) {
            logger.error("Error while trying to kill process tree", e);
        }
    }

    static {

        Thread cleanupThread = new Thread(() -> {
            try {
                Path downloadsDir = Paths.get(System.getProperty("user.home"), "Downloads");
                if (Files.exists(downloadsDir)) {
                    try (java.util.stream.Stream<Path> stream = Files.list(downloadsDir)) {
                        stream.filter(Files::isDirectory)
                                .filter(p -> p.getFileName().toString().startsWith(".NFDownloader_"))
                                .forEach(p -> {
                                    logger.info("Startup sweep: Found orphaned temp directory. Deleting: {}", p);
                                    deleteDirectoryRecursively(p);
                                });
                    }
                }
            } catch (Exception e) {
                logger.error("Failed to run startup sweep for orphaned temp folders", e);
            }
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(TimeUnit.HOURS.toMillis(1));
                    long now = System.currentTimeMillis();
                    advancedDownloadsMap.entrySet().removeIf(entry -> {
                        AdvancedContext ctx = entry.getValue();
                        if (ctx.pauseRequested.get() && (now - ctx.creationTime > TimeUnit.HOURS.toMillis(12))) {
                            logger.info("Removing stale paused download from memory: {}", entry.getKey());
                            if (ctx.tempDir != null && Files.exists(ctx.tempDir)) {
                                deleteDirectoryRecursively(ctx.tempDir);
                            }
                            return true;
                        }
                        return false;
                    });
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        cleanupThread.setDaemon(true);
        cleanupThread.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("App shutting down. Killing active processes and cleaning temp folders...");
            Process singleProcess = currentProcess;
            if (singleProcess != null && singleProcess.isAlive()) {
                killProcessTree(singleProcess);
            }
            Path path = currentTempDirRef.get();
            if (path != null && Files.exists(path)) {
                deleteDirectoryRecursively(path);
            }
            advancedDownloadsMap.values().forEach(ctx -> {
                if (ctx.process != null && ctx.process.isAlive()) {
                    killProcessTree(ctx.process);
                }
                if (ctx.tempDir != null && Files.exists(ctx.tempDir)) {
                    deleteDirectoryRecursively(ctx.tempDir);
                }
            });
        }));
    }

    private static void waitForUpdateIfNeeded(Session session) {
        if (App.isYtDlpUpdating) {
            logger.info("Download requested while background update is running. Waiting...");
            sendMessage(session, DownloadMessage.updating());

            int waitCounter = 0;
            while (App.isYtDlpUpdating && waitCounter < 120) {
                if (cancellationRequested.get()) {
                    return;
                }
                try {
                    Thread.sleep(500);
                    waitCounter++;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            if (waitCounter >= 120) {
                logger.warn("Waited too long for update (60s). Forcing download start.");
            } else {
                logger.info("Background update finished. Proceeding with download.");
            }

            sendMessage(session, DownloadMessage.starting());
        }
    }

    public static void startDownload(String youtubeUrl, String directUrl, String customTitle, boolean isPlaylist, String formatId, String destinationPath, boolean isNetfree, Session session, SubsOptions subs) {
        downloadExecutor.submit(() -> runDownloadFlow(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, destinationPath, isNetfree, session, subs));
    }

    public static void startDownloadQueue(List<String> urls, String formatId, String destinationPath, boolean isNetfree,
            Session session, String playlistTitle, String language) {
        downloadExecutor.submit(() -> {
            cancellationRequested.set(false);
            waitForUpdateIfNeeded(session);
            if (cancellationRequested.get()) {
                sendMessage(session, DownloadMessage.cancelled());
                return;
            }
            Path queueFinalDir;
            Path basePath;
            if (destinationPath != null && !destinationPath.isEmpty()) {
                try {
                    basePath = Paths.get(destinationPath);
                } catch (InvalidPathException e) {
                    basePath = Paths.get(System.getProperty("user.home"), "Downloads");
                }
            } else {
                basePath = Paths.get(System.getProperty("user.home"), "Downloads");
            }
            if (playlistTitle != null) {
                String lang = (language != null) ? language : "en";
                String safeTitle = playlistTitle.replaceAll("[\\\\/:*?\"<>|]", "_");
                String prefix = "en".equals(lang) ? "Playlist" : "פלייליסט";
                String folderName = prefix + " - " + safeTitle;
                queueFinalDir = basePath.resolve(folderName);
                logger.info("Playlist download detected. Creating dedicated folder: {}", queueFinalDir);
            } else {

                queueFinalDir = basePath;
                logger.info("Multi-link download detected. No dedicated folder will be created.");
            }
            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            Path tempDir = Paths.get(System.getProperty("user.home"), "Downloads", ".NFDownloader_Temp_" + timeStamp);
            currentTempDirRef.set(tempDir);

            try {
                Files.createDirectories(tempDir);
                Files.createDirectories(queueFinalDir);

                logger.info("Starting queue download. Final Dir: {}", queueFinalDir);

                int successCount = 0;
                int failureCount = 0;
                List<String> successfulFiles = new ArrayList<>();

                for (int i = 0; i < urls.size(); i++) {
                    if (cancellationRequested.get()) {
                        break;
                    }
                    String url = urls.get(i);
                    sendMessage(session, DownloadMessage.playlistProgress(String.valueOf(i + 1), String.valueOf(urls.size())));

                    DownloadResult result = runDownloadFlowInternal(url, null, null, false, formatId, isNetfree, session, true, null);
                    if (result.isSuccess()) {
                        successCount++;
                        if (result.getFinalFileName() != null) {
                            successfulFiles.add(result.getFinalFileName());
                        }
                    } else {
                        failureCount++;
                        logger.error("Item failed: {}", url);
                    }
                }

                if (cancellationRequested.get()) {
                    sendMessage(session, DownloadMessage.cancelled());
                    return;
                }

                if (successCount > 0) {
                    moveFinalFiles(tempDir, queueFinalDir.toString());
                }

                sendMessage(session, DownloadMessage.queueComplete(successCount, failureCount, successfulFiles, queueFinalDir.toString()));

            } catch (Exception e) {
                logger.error("Error during queue processing", e);
                sendMessage(session, DownloadMessage.error("Critical error in queue processing."));
            } finally {
                deleteDirectoryRecursively(currentTempDirRef.get());
                currentTempDirRef.set(null);
                cancellationRequested.set(false);
            }
        });
    }

    private static DownloadResult runDownloadFlowInternal(String youtubeUrl, String directUrl, String customTitle, boolean isPlaylist, String formatId,
            boolean isNetfree, Session session, boolean isQueueItem, SubsOptions subs) {
        String proxyUrl = isNetfree ? "http://8.8.8.8:80" : null;
        DownloadResult result = performDownloadAttempt(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, proxyUrl, session, subs);

        if (isNetfree && !result.isSuccess() && !cancellationRequested.get()
                && !result.getErrorMessage().contains("Requested format is not available")) {
            logger.warn("Download failed with proxy 8.8.8.8. Retrying with proxy 1.1.1.1...");
            proxyUrl = "http://1.1.1.1:80";
            if (!isQueueItem) {
                sendMessage(session, DownloadMessage.starting());
            }
            result = performDownloadAttempt(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, proxyUrl, session, subs);
        }

        if (!result.isSuccess() && !cancellationRequested.get()
                && result.getErrorMessage().contains("Requested format is not available")) {

            boolean isYouTube = youtubeUrl.contains("youtube.com") || youtubeUrl.contains("youtu.be");
            if (!isYouTube) {
                logger.warn("Format not available on generic site. Retrying with automatic FFmpeg downscaling...");
                String requestedHeight = "720";
                if (formatId.contains("1080")) {
                    requestedHeight = "1080";
                } else if (formatId.contains("480")) {
                    requestedHeight = "480";
                }
                result = performDownloadAttempt(youtubeUrl, directUrl, "fallback_" + requestedHeight + "p", isPlaylist, "fallback_" + requestedHeight + "p", proxyUrl, session, subs);
            }
        }

        if (!result.isSuccess() && !cancellationRequested.get()
                && result.getErrorMessage().contains("Requested format is not available")) {
            logger.warn("Download failed with a potential version issue. Attempting update.");
            boolean updateSucceeded = performUpdate(session);

            if (updateSucceeded) {
                logger.info("Update seems successful. Retrying download.");
                if (!isQueueItem) {
                    sendMessage(session, DownloadMessage.starting());
                }
                result = performDownloadAttempt(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, proxyUrl, session, subs);
            }
        }
        return result;
    }

    private static void runDownloadFlow(String youtubeUrl, String directUrl, String customTitle, boolean isPlaylist, String formatId, String destinationPath, boolean isNetfree, Session session, SubsOptions subs) {
        {
            cancellationRequested.set(false);
            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            Path tempDir = Paths.get(System.getProperty("user.home"), "Downloads", ".NFDownloader_Single_" + timeStamp);
            currentTempDirRef.set(tempDir);

            try {
                Files.createDirectories(tempDir);
                sendMessage(session, DownloadMessage.starting());
                DownloadResult result = runDownloadFlowInternal(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, isNetfree, session, false, subs);
                if (cancellationRequested.get()) {
                    sendMessage(session, DownloadMessage.cancelled());
                } else if (result.isSuccess()) {

                    if (subs != null) {
                        String subsError = fetchSubtitlesIntoDir(youtubeUrl, directUrl, customTitle, tempDir,
                                isNetfree ? "http://8.8.8.8:80" : null, subs, p -> currentProcess = p);

                        sendMessage(session, DownloadMessage.subsStatus(subsError));

                        if (subsError == null) {
                            if ("burn".equals(subs.type)) {
                                sendMessage(session, DownloadMessage.processing());
                                burnSubtitles(tempDir, p -> currentProcess = p);
                            } else if ("embed".equals(subs.type)) {
                                sendMessage(session, DownloadMessage.processing());
                                embedSubtitles(tempDir, p -> currentProcess = p);
                            }
                        }
                    }
                    Path finalDest = moveFinalFiles(tempDir, destinationPath);
                    sendMessage(session, DownloadMessage.success(finalDest.toString()));
                } else {
                    sendMessage(session, DownloadMessage.error(result.getErrorMessage()));
                }
            } catch (IOException e) {
                logger.error("Error during single download flow", e);
                sendMessage(session, DownloadMessage.error("A critical error occurred while managing the download."));
            } finally {
                deleteDirectoryRecursively(currentTempDirRef.get());
                currentTempDirRef.set(null);
                cancellationRequested.set(false);
            }
        }
    }

    private static Path moveFinalFiles(Path sourceDir, String destinationPath) {
        Path targetDir;
        try {
            if (destinationPath != null && !destinationPath.isEmpty()) {
                targetDir = Paths.get(destinationPath);
            } else {
                targetDir = Paths.get(System.getProperty("user.home"), "Downloads");
            }
            Files.createDirectories(targetDir);
        } catch (InvalidPathException | IOException e) {
            logger.error("Invalid or inaccessible destination path '{}'. Falling back to default Downloads folder.", destinationPath, e);
            targetDir = Paths.get(System.getProperty("user.home"), "Downloads");
        }

        final Path finalTargetDir = targetDir;
        Path primaryFile = targetDir;

        try (Stream<Path> stream = Files.list(sourceDir)) {
            List<Path> files = stream.collect(java.util.stream.Collectors.toList());
            for (Path path : files) {
                try {
                    String fileName = path.getFileName().toString();
                    Path target = finalTargetDir.resolve(fileName);

                    if (Files.exists(target)) {
                        String nameWithoutExt = fileName;
                        String ext = "";
                        int dotIndex = fileName.lastIndexOf('.');
                        if (dotIndex > 0) {
                            nameWithoutExt = fileName.substring(0, dotIndex);
                            ext = fileName.substring(dotIndex);
                        }

                        int counter = 1;
                        while (Files.exists(target)) {
                            target = finalTargetDir.resolve(nameWithoutExt + " (" + counter + ")" + ext);
                            counter++;
                        }
                    }

                    Files.move(path, target);
                    logger.info("Moved final file {} to {}", path, target);
                    String n = target.getFileName().toString().toLowerCase();
                    if (!n.endsWith(".srt") && !n.endsWith(".vtt") && !n.endsWith(".ass")) {
                        primaryFile = target;
                    } else if (primaryFile == targetDir) {
                        primaryFile = target;
                    }
                } catch (IOException e) {
                    logger.error("Failed to move final file {}", path, e);
                }
            }
        } catch (IOException e) {
            logger.error("Could not list files in temp dir {} to move them.", sourceDir, e);
        }
        return primaryFile;
    }

    private static DownloadResult performDownloadAttempt(String youtubeUrl, String directUrl, String customTitle, boolean isPlaylist, String formatId, String proxyUrl, Session session, SubsOptions subs) {
        List<String> command = buildDownloadCommand(youtubeUrl, directUrl, customTitle, isPlaylist, formatId, currentTempDirRef.get(), proxyUrl, null, subs);
        int attempts = 0;
        while (attempts < 3) {
            attempts++;

            sendMessage(session, DownloadMessage.starting());

            waitForUpdateIfNeeded(session);
            if (cancellationRequested.get()) {
                return new DownloadResult(false, "Cancelled", null);
            }

            ProcessBuilder processBuilder = new ProcessBuilder(command);
            Process process = null;

            try {
                process = processBuilder.start();
                currentProcess = process;

                StringBuilder errorOutput = new StringBuilder();
                final AtomicReference<String> finalFileName = new AtomicReference<>();
                final AtomicBoolean isNetfreeBlocked = new AtomicBoolean(false);
                final AtomicBoolean isCorruptedBinary = new AtomicBoolean(false);

                StreamGobbler outputGobbler = new StreamGobbler(process.getInputStream(), line -> {

                    if (line.startsWith("[debug] ")) {
                        return;
                    }
                    if (line.startsWith("MPS_METADATA:")) {
                        try {
                            String data = line.substring("MPS_METADATA:".length());
                            int splitIndex = data.lastIndexOf("|");
                            if (splitIndex != -1) {
                                String parsedTitle = data.substring(0, splitIndex).trim();
                                String thumbnail = data.substring(splitIndex + 1).trim();
                                logger.info("Found metadata - Title: {}, Thumb: {}", parsedTitle, thumbnail);
                                sendMessage(session, DownloadMessage.metadata(parsedTitle, thumbnail));
                            }
                        } catch (Exception e) {
                            logger.error("Failed to parse metadata line: {}", line, e);
                        }
                        return;
                    }

                    logger.info("yt-dlp: {}", line);

                    Matcher destinationMatcher = destinationFilePattern.matcher(line);
                    if (destinationMatcher.find()) {
                        finalFileName.set(Paths.get(destinationMatcher.group(1).trim()).getFileName().toString());
                    }

                    Matcher progressMatcher = progressPattern.matcher(line);
                    if (progressMatcher.find()) {
                        sendMessage(session,
                                DownloadMessage.progress(progressMatcher.group(1), progressMatcher.group(2).trim()));
                    }

                    if (isPlaylist) {
                        Matcher playlistMatcher = playlistProgressPattern.matcher(line);
                        if (playlistMatcher.find()) {
                            sendMessage(session, DownloadMessage.playlistProgress(playlistMatcher.group(1),
                                    playlistMatcher.group(2)));
                        }
                    }
                    if (line.contains("[Merger] Merging formats")) {
                        sendMessage(session, DownloadMessage.merging());
                    } else if (line.startsWith("[ExtractAudio]")
                            || line.startsWith("[ffmpeg]")
                            || line.startsWith("[Metadata]")
                            || line.startsWith("[ThumbnailsConvertor]")) {
                        sendMessage(session, DownloadMessage.processing());
                    }
                });
                StreamGobbler errorGobbler = new StreamGobbler(process.getErrorStream(), line -> {

                    if (line.startsWith("[debug] ")) {
                        return;
                    }

                    boolean isStatusLine = line.startsWith("[ExtractAudio]")
                            || line.startsWith("[ffmpeg]")
                            || line.startsWith("[Metadata]")
                            || line.startsWith("[ThumbnailsConvertor]")
                            || line.startsWith("[EmbedThumbnail]")
                            || line.startsWith("[Merger]")
                            || line.startsWith("Deleting");

                    boolean isErrorLine = line.contains("ERROR:")
                            || line.contains("WARNING:")
                            || line.contains("HTTP Error 418: Blocked by NetFree")
                            || line.contains("zlib.error")
                            || line.contains("Permission denied");
                    if (isStatusLine) {

                        logger.info("yt-dlp-status: {}", line);
                    } else if (isErrorLine) {

                        logger.error("yt-dlp-error: {}", line);
                        errorOutput.append(line).append("\n");
                    }
                    if (line.contains("[Merger] Merging formats")) {
                        sendMessage(session, DownloadMessage.merging());
                    } else if (line.startsWith("[ExtractAudio]")
                            || line.startsWith("[ffmpeg]")
                            || line.startsWith("[Metadata]")
                            || line.startsWith("[ThumbnailsConvertor]")) {
                        sendMessage(session, DownloadMessage.processing());
                    }

                    if (line.contains("HTTP Error 418: Blocked by NetFree")) {
                        if (!isNetfreeBlocked.get()) {
                            isNetfreeBlocked.set(true);
                            sendMessage(session, DownloadMessage.netfreeBlocked());
                        }
                    }
                    if (line.contains("zlib.error") || line.contains("Failed to execute script")
                            || line.contains("Permission denied")) {
                        isCorruptedBinary.set(true);
                    }
                });
                ExecutorService gobblerExecutor = Executors.newFixedThreadPool(2);
                gobblerExecutor.submit(outputGobbler);
                gobblerExecutor.submit(errorGobbler);

                int exitCode = process.waitFor();
                gobblerExecutor.shutdown();
                gobblerExecutor.awaitTermination(10, TimeUnit.SECONDS);
                if (cancellationRequested.get()) {
                    return new DownloadResult(false, "Cancelled", null);
                }
                if (exitCode != 0 && (isCorruptedBinary.get() || App.isYtDlpUpdating)) {
                    logger.warn("Download failed likely due to active update (Exit: {}, Corrupted: {}). Retrying...",
                            exitCode, isCorruptedBinary.get());
                    waitForUpdateIfNeeded(session);
                    continue;
                }

                if (isNetfreeBlocked.get()) {
                    return new DownloadResult(false, "Blocked by NetFree", null);
                }

                if (exitCode == 0) {
                    return new DownloadResult(true, null, finalFileName.get());
                }

                return new DownloadResult(false, errorOutput.toString(), null);

            } catch (Exception e) {
                if (App.isYtDlpUpdating || e.getMessage().contains("Access is denied")) {
                    logger.warn("Failed to start process (locked file). Waiting for update...");
                    waitForUpdateIfNeeded(session);
                    continue;
                }

                if (cancellationRequested.get()) {
                    return new DownloadResult(false, "Cancelled", null);
                }
                return new DownloadResult(false, e.getMessage(), null);
            } finally {
                currentProcess = null;
            }
        }

        return new DownloadResult(false, "Failed to complete download after retries.", null);
    }

    private static boolean performUpdate(Session session) {
        sendMessage(session, DownloadMessage.updateCheck());
        List<String> command = buildUpdateCommand();
        logger.info("Executing update command: {}", String.join(" ", command));
        try {
            ProcessBuilder processBuilder = new ProcessBuilder(command);
            Process process = processBuilder.start();
            StringBuilder commandOutput = new StringBuilder();

            ExecutorService updateGobblerExecutor = Executors.newFixedThreadPool(2);

            StreamGobbler outputGobbler = new StreamGobbler(process.getInputStream(), line -> {
                logger.info("yt-dlp-update: {}", line);
                if (line.contains("Updating to")) {
                    sendMessage(session, DownloadMessage.updating());
                }
                commandOutput.append(line).append("\n");
            });
            StreamGobbler errorGobbler = new StreamGobbler(process.getErrorStream(), line -> {
                logger.error("yt-dlp-update-error: {}", line);
                commandOutput.append(line).append("\n");
            });

            updateGobblerExecutor.submit(outputGobbler);
            updateGobblerExecutor.submit(errorGobbler);
            int exitCode = process.waitFor();
            updateGobblerExecutor.shutdown();
            String output = commandOutput.toString();

            if (exitCode != 0 || output.contains("is up to date")) {
                logger.warn("yt-dlp is already up to date or update failed.");
                return false;
            }
            logger.info("yt-dlp update completed.");
            return true;
        } catch (Exception e) {
            logger.error("An exception occurred during update process", e);
            return false;
        }
    }

    private static List<String> buildDownloadCommand(String youtubeUrl, String directUrl, String customTitle, boolean isPlaylist, String formatId, Path tempOutputDir, String proxyUrl, String cookiesFile, SubsOptions subs) {
        List<String> command = new ArrayList<>();
        command.add(PathUtils.getBinDirectory().resolve("yt-dlp.exe").toString());
        command.add("--verbose");
        command.add("--encoding");
        command.add("utf-8");

        if (proxyUrl != null && !proxyUrl.isEmpty()) {
            logger.info("Proxy detected. Applying specific settings: {}", proxyUrl);
            command.add("--proxy");
            command.add(proxyUrl);
        }

        if (cookiesFile != null && !cookiesFile.isEmpty()) {
            command.add("--cookies");
            command.add(cookiesFile);
        }

        command.add("--no-check-certificates");
        command.add("--progress");
        command.add("--socket-timeout");
        command.add("20");
        command.add("--retries");
        command.add("3");
        command.add("--fragment-retries");
        command.add("3");

        Path jsRuntime = PathUtils.getBinDirectory().resolve("qjs.exe");
        if (Files.exists(jsRuntime)) {
            command.add("--js-runtimes");
            command.add("quickjs:" + jsRuntime.toString());
        }

        command.add("--ffmpeg-location");
        command.add(PathUtils.getBinDirectory().resolve("ffmpeg.exe").toString());
        command.add("--print");
        command.add("before_dl:MPS_METADATA:%(title)s|%(thumbnail)s");
        String outputTemplate = "%(title)s.%(ext)s";
        if (customTitle != null && !customTitle.trim().isEmpty()) {
            String safeTitle = customTitle.replaceAll("[\\\\/:*?\"<>|]", "_");
            outputTemplate = safeTitle + ".%(ext)s";
        }

        command.add("--output");
        command.add(isPlaylist ? "%(playlist)s/%(playlist_index)s - " + outputTemplate : outputTemplate);
        command.add(isPlaylist ? "--yes-playlist" : "--no-playlist");

        if (formatId != null && formatId.startsWith("fallback_")) {

            String height = formatId.replace("fallback_", "").replace("p", "");
            logger.info("Fallback: Force downloading best available format and resizing to {}p using FFmpeg", height);

            command.add("-f");
            command.add("best/bestvideo+bestaudio");
            command.add("--recode-video");
            command.add("mp4");
            command.add("--postprocessor-args");

            command.add("VideoConvertor:-vf scale=-2:" + height + " -preset ultrafast");

        } else if (formatId != null && !formatId.isEmpty()) {
            command.add("-f");
            final String[] fullMetadataFlags = {"--embed-thumbnail", "--embed-metadata", "--add-metadata"};
            final String[] textOnlyMetadataFlags = {"--embed-metadata", "--add-metadata"};
            switch (formatId) {
                case "mp3_high":
                case "mp3_medium":
                case "mp3_low":
                    command.add("bestaudio");
                    command.add("--extract-audio");
                    command.add("--audio-format");
                    command.add("mp3");
                    command.add("--audio-quality");
                    if (formatId.equals("mp3_high")) {
                        command.add("0");
                    } else if (formatId.equals("mp3_medium")) {
                        command.add("5");
                    } else {
                        command.add("9");
                    }
                    command.addAll(List.of(fullMetadataFlags));
                    break;
                case "generic_audio":

                    command.add("bestaudio/best");
                    command.add("--extract-audio");
                    command.add("--audio-format");
                    command.add("mp3");
                    command.add("--audio-quality");
                    command.add("0");
                    command.addAll(List.of(textOnlyMetadataFlags));
                    break;
                case "generic_video":

                    command.add("bestvideo+bestaudio/best");
                    command.add("--merge-output-format");
                    command.add("mp4");
                    break;
                case "raw_audio":
                    command.add("bestaudio");
                    command.addAll(List.of(textOnlyMetadataFlags));
                    break;
                default:
                    command.add(formatId);
                    command.addAll(List.of(fullMetadataFlags));
                    break;
            }
        } else {
            command.add("-f");
            command.add("bestaudio");
            command.add("--extract-audio");
            command.add("--audio-format");
            command.add("mp3");
            command.add("--audio-quality");
            command.add("0");
            command.addAll(List.of("--embed-thumbnail", "--embed-metadata", "--add-metadata"));
        }
        command.add("-P");
        command.add(tempOutputDir.toString());
        if (directUrl != null && !directUrl.trim().isEmpty()) {
            logger.info("Using direct URL from Hidden Tunnel.");
            command.add(directUrl);
        } else {
            command.add(youtubeUrl);
        }
        command.add("--postprocessor-args");
        command.add("VideoConvertor:-preset ultrafast");
        command.add("--postprocessor-args");
        command.add("VideoRemuxer:-preset ultrafast");

        return command;
    }

    private static List<String> buildUpdateCommand() {
        List<String> command = new ArrayList<>();
        command.add(PathUtils.getBinDirectory().resolve("yt-dlp.exe").toString());
        command.add("-U");
        command.add("--no-check-certificates");
        return command;
    }

    private static void sendMessage(Session session, DownloadMessage message) {
        try {
            String jsonMessage = objectMapper.writeValueAsString(message);

            for (Session s : App.getActiveSessions().values()) {
                if (s != null && s.isOpen()) {
                    s.getRemote().sendString(jsonMessage);
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to send WebSocket message", e);
        }
    }

    private static void deleteDirectoryRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        logger.info("Starting robust deletion for: {}", path);
        for (int i = 1; i <= 10; i++) {
            try {

                try (Stream<Path> walk = Files.walk(path)) {
                    walk.sorted(Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(file -> {

                                if (!file.delete() && file.exists()) {

                                    throw new RuntimeException("Failed to delete " + file.getAbsolutePath());
                                }
                            });
                }
                if (!Files.exists(path)) {
                    logger.info("Directory deleted successfully on attempt {}", i);
                    return;
                }
            } catch (Exception e) {

                logger.warn("Attempt {} to delete temp dir failed (File likely locked). Retrying...", i);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        logger.error("Gave up deleting directory after multiple attempts: {}", path);
    }

    public static void cancelAdvancedDownload(String downloadId) {
        AdvancedContext ctx = advancedDownloadsMap.get(downloadId);
        if (ctx != null) {

            boolean wasPaused = ctx.pauseRequested.get() && (ctx.process == null || !ctx.process.isAlive());

            ctx.cancellationRequested.set(true);
            ctx.pauseRequested.set(false);

            if (ctx.process != null && ctx.process.isAlive()) {
                logger.info("Cancelling active advanced download {}", downloadId);
                killProcessTree(ctx.process);
            }
            if (wasPaused && ctx.tempDir != null) {
                logger.info("Cleaning up temp folder for a PAUSED download that was cancelled: {}", ctx.tempDir);
                deleteDirectoryRecursively(ctx.tempDir);
                advancedDownloadsMap.remove(downloadId);
            }
        }
    }

    public static void pauseAdvancedDownload(String downloadId) {
        AdvancedContext ctx = advancedDownloadsMap.get(downloadId);
        if (ctx != null) {
            ctx.pauseRequested.set(true);
            ctx.cancellationRequested.set(true);
            if (ctx.process != null && ctx.process.isAlive()) {
                logger.info("Pausing advanced download {}", downloadId);
                killProcessTree(ctx.process);
            }
        }
    }

    public static void startAdvancedDownload(String downloadId, String youtubeUrl, String directUrl, String customTitle, String customThumbnail, String formatId, String destinationPath, boolean isNetfree, Session session, boolean isVideo, String playlistTitle, String qualityText, String cookies, SubsOptions subs) {
        
        AdvancedContext ctx = advancedDownloadsMap.get(downloadId);
        if (ctx == null) {
            ctx = new AdvancedContext();
            ctx.downloadId = downloadId;
            ctx.url = youtubeUrl;
            ctx.directUrl = directUrl;     
            ctx.customTitle = customTitle; 
            ctx.customThumbnail = customThumbnail; 
            ctx.formatId = formatId;
            ctx.destinationPath = destinationPath;
            ctx.isNetfree = isNetfree;
            ctx.isVideo = isVideo;
            ctx.playlistTitle = playlistTitle;
            ctx.qualityText = qualityText;
            ctx.cookies = cookies;
            ctx.subs = subs;                 
            ctx.currentState = "requesting"; 
            
            
            ctx.title = (customTitle != null && !customTitle.trim().isEmpty()) ? customTitle : "טוען נתונים...";
            ctx.thumbnail = (customThumbnail != null && !customThumbnail.trim().isEmpty()) ? customThumbnail : "placeholder.jpg";
            
            advancedDownloadsMap.put(downloadId, ctx);
        } else {

            ctx.pauseRequested.set(false);
            ctx.cancellationRequested.set(false);
            ctx.currentState = "reconnecting";
            if (cookies != null && !cookies.isEmpty()) {
                ctx.cookies = cookies;
            }
        }

        final AdvancedContext finalCtx = ctx;
        advancedDownloadExecutor.submit(() -> runAdvancedDownloadFlow(finalCtx, session));
    }

    private static void runAdvancedDownloadFlow(AdvancedContext ctx, Session session) {
        String downloadId = ctx.downloadId;
        Path tempDir = Paths.get(System.getProperty("user.home"), "Downloads", ".NFDownloader_Adv_" + downloadId);
        ctx.tempDir = tempDir;
        String destinationPath = ctx.destinationPath;

        if (ctx.playlistTitle != null && !ctx.playlistTitle.trim().isEmpty()) {
            Path base = (destinationPath != null && !destinationPath.isEmpty()) ? Paths.get(destinationPath) : Paths.get(System.getProperty("user.home"), "Downloads");
            String safeTitle = ctx.playlistTitle.replaceAll("[\\\\/:*?\"<>|]", "_");
            destinationPath = base.resolve("Playlist - " + safeTitle).toString();
        }

        try {
            Files.createDirectories(tempDir);

            if (App.isYtDlpUpdating) {
                int waitCounter = 0;
                while (App.isYtDlpUpdating && waitCounter < 120 && !ctx.cancellationRequested.get()) {
                    Thread.sleep(500);
                    waitCounter++;
                }
            }

            if (ctx.cancellationRequested.get() && !ctx.pauseRequested.get()) {
                return;
            }

            String proxyUrl = ctx.isNetfree ? "http://8.8.8.8:80" : null;
            DownloadResult result = performAdvancedDownloadAttempt(ctx, downloadId, ctx.url, ctx.formatId, tempDir, proxyUrl, session, ctx.isVideo);
            if (!result.isSuccess() && !ctx.cancellationRequested.get()
                    && result.getErrorMessage().contains("Requested format is not available")
                    && !ctx.url.contains("youtube.com") && !ctx.url.contains("youtu.be")) {

                logger.warn("Advanced format not available on generic site. Triggering FFmpeg fallback...");
                String requestedHeight = "720";
                if (ctx.formatId.contains("1080")) {
                    requestedHeight = "1080";
                } else if (ctx.formatId.contains("480")) {
                    requestedHeight = "480";
                }

                ctx.formatId = "fallback_" + requestedHeight + "p";
                result = performAdvancedDownloadAttempt(ctx, downloadId, ctx.url, ctx.formatId, tempDir, proxyUrl, session, ctx.isVideo);
            }

            if (ctx.pauseRequested.get()) {
                logger.info("Advanced download {} paused.", downloadId);
                return;
            }
            if (ctx.cancellationRequested.get()) {
                sendAdvancedMessage(session, DownloadMessage.cancelled(), downloadId);
            } else if (result.isSuccess()) {

                if (ctx.subs != null) {
                    String subsError = fetchSubtitlesIntoDir(ctx.url, ctx.directUrl, ctx.customTitle, tempDir,
                            ctx.isNetfree ? "http://8.8.8.8:80" : null, ctx.subs, p -> ctx.process = p);

                    sendAdvancedMessage(session, DownloadMessage.subsStatus(subsError), downloadId);

                    if (subsError == null) {
                        if ("burn".equals(ctx.subs.type)) {
                            ctx.currentState = "processing";
                            sendAdvancedMessage(session, DownloadMessage.processing(), downloadId);
                            burnSubtitles(tempDir, p -> ctx.process = p);
                        } else if ("embed".equals(ctx.subs.type)) {
                            ctx.currentState = "processing";
                            sendAdvancedMessage(session, DownloadMessage.processing(), downloadId);
                            embedSubtitles(tempDir, p -> ctx.process = p);
                        }
                    }
                }
                Path finalDest = moveFinalFiles(tempDir, destinationPath);
                sendAdvancedMessage(session, DownloadMessage.success(finalDest.toString()), downloadId);
            } else {

                ctx.currentState = "error";
                sendAdvancedMessage(session, DownloadMessage.error(result.getErrorMessage()), downloadId);
            }
        } catch (Exception e) {
            logger.error("Advanced download flow error", e);
            sendAdvancedMessage(session, DownloadMessage.error("Critical error in advanced download"), downloadId);
        } finally {
            if (!ctx.pauseRequested.get()) {
                advancedDownloadsMap.remove(downloadId);
                deleteDirectoryRecursively(tempDir);
            }
        }
    }

    public static void sendCurrentState(Session session) {
        List<DownloadMessage.ActiveDownloadState> states = new ArrayList<>();
        List<AdvancedContext> sortedContexts = new ArrayList<>(advancedDownloadsMap.values());
        sortedContexts.sort(java.util.Comparator.comparingLong(c -> c.creationTime));

        for (AdvancedContext ctx : sortedContexts) {
            DownloadMessage.ActiveDownloadState state = new DownloadMessage.ActiveDownloadState();
            state.id = ctx.downloadId;
            state.url = ctx.url;
            state.isVideo = ctx.isVideo;
            state.qualityText = ctx.qualityText;
            state.title = ctx.title;
            state.thumbnail = ctx.thumbnail;
            state.isPaused = ctx.pauseRequested.get();
            state.formatId = ctx.formatId;
            state.destinationPath = ctx.destinationPath;
            state.isNetfree = ctx.isNetfree;
            state.playlistTitle = ctx.playlistTitle;
            state.currentState = ctx.currentState;
            state.lastPercent = ctx.lastPercent;
            state.lastSpeed = ctx.lastSpeed;

            states.add(state);
        }
        boolean isSingle = (currentProcess != null && currentProcess.isAlive());
        sendMessage(session, DownloadMessage.restoreState(states, isSingle));
    }

    private static DownloadResult performAdvancedDownloadAttempt(AdvancedContext ctx, String downloadId, String youtubeUrl, String formatId, Path tempDir, String proxyUrl, Session session, boolean isVideo) {

        Path cookiePath = null;
        String cookiesFile = null;
        if (ctx.cookies != null && !ctx.cookies.trim().isEmpty()) {
            try {

                cookiePath = Files.createTempFile(".nfdl_cookies_", ".txt");
                cookiePath.toFile().deleteOnExit();
                try {
                    Files.setAttribute(cookiePath, "dos:hidden", true);
                } catch (Exception ignored) {

                }

                Files.write(cookiePath, ctx.cookies.getBytes(StandardCharsets.UTF_8));
                cookiesFile = cookiePath.toString();
            } catch (Exception e) {
                logger.warn("Failed to write cookies file for download {}", downloadId, e);
            }
        }

        List<String> command = buildDownloadCommand(ctx.url, ctx.directUrl, ctx.customTitle, false, ctx.formatId, tempDir, proxyUrl, cookiesFile, ctx.subs);
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        try {
            Process process = processBuilder.start();
            ctx.process = process;

            StringBuilder errorOutput = new StringBuilder();
            AtomicReference<String> finalFileName = new AtomicReference<>();
            AtomicBoolean isNetfreeBlocked = new AtomicBoolean(false);

            StreamGobbler outputGobbler = new StreamGobbler(process.getInputStream(), line -> {
                if (line.startsWith("[debug] ")) {
                    return;
                }

                if (line.startsWith("MPS_METADATA:")) {
                    try {
                        ctx.currentState = "downloading";
                        String data = line.substring("MPS_METADATA:".length());
                        int splitIndex = data.lastIndexOf("|");
                        if (splitIndex != -1) {
                            String parsedTitle = data.substring(0, splitIndex).trim();
                            String thumbnail = data.substring(splitIndex + 1).trim();

                            boolean isYouTube = ctx.url.contains("youtube.com") || ctx.url.contains("youtu.be");
                            boolean hasCustomTitle = ctx.customTitle != null && !ctx.customTitle.trim().isEmpty();

                            
                            if (isYouTube || !hasCustomTitle) {
                                ctx.title = parsedTitle;
                                ctx.thumbnail = thumbnail;
                            } else {
                                
                                ctx.title = ctx.customTitle;
                                if (ctx.customThumbnail != null && !ctx.customThumbnail.trim().isEmpty()) {
                                    ctx.thumbnail = ctx.customThumbnail;
                                }
                            }

                            String finalTitle = ctx.title;
                            String finalThumb = ctx.thumbnail;

                            
                            sendAdvancedMessage(session, DownloadMessage.metadata(finalTitle, finalThumb), downloadId);
                        }
                    } catch (Exception e) {
                        logger.error("Failed to parse metadata", e);
                    }
                    return;
                }

                Matcher destinationMatcher = destinationFilePattern.matcher(line);
                if (destinationMatcher.find()) {
                    finalFileName.set(Paths.get(destinationMatcher.group(1).trim()).getFileName().toString());
                }

                Matcher progressMatcher = progressPattern.matcher(line);
                if (progressMatcher.find()) {
                    ctx.currentState = "downloading";
                    ctx.lastPercent = progressMatcher.group(1);
                    ctx.lastSpeed = progressMatcher.group(2).trim();

                    sendAdvancedMessage(session, DownloadMessage.progress(progressMatcher.group(1), progressMatcher.group(2).trim()), downloadId);
                }

                if (line.contains("[Merger] Merging formats")) {
                    ctx.currentState = "merging";
                    sendAdvancedMessage(session, DownloadMessage.merging(), downloadId);
                } else if (line.startsWith("[ExtractAudio]") || line.startsWith("[ffmpeg]") || line.startsWith("[Metadata]") || line.startsWith("[ThumbnailsConvertor]")) {
                    ctx.currentState = "processing";
                    sendAdvancedMessage(session, DownloadMessage.processing(), downloadId);

                }
            });

            StreamGobbler errorGobbler = new StreamGobbler(process.getErrorStream(), line -> {
                if (line.startsWith("[debug] ")) {
                    return;
                }
                boolean isErrorLine = line.contains("ERROR:")
                        || line.contains("WARNING:")
                        || line.contains("HTTP Error 418: Blocked by NetFree")
                        || line.contains("Permission denied");
                if (isErrorLine) {
                    errorOutput.append(line).append("\n");
                    logger.error("Adv-Error [{}]: {}", downloadId, line);
                }

                if (line.contains("[Merger]")) {
                    ctx.currentState = "merging";
                    sendAdvancedMessage(session, DownloadMessage.merging(), downloadId);
                } else if (line.startsWith("[ExtractAudio]") || line.startsWith("[ffmpeg]") || line.startsWith("[Metadata]")) {
                    ctx.currentState = "processing";
                    sendAdvancedMessage(session, DownloadMessage.processing(), downloadId);
                }

                if (line.contains("HTTP Error 418: Blocked by NetFree")) {
                    isNetfreeBlocked.set(true);
                }
            });

            ExecutorService gobblerExecutor = Executors.newFixedThreadPool(2);
            gobblerExecutor.submit(outputGobbler);
            gobblerExecutor.submit(errorGobbler);

            int exitCode = process.waitFor();
            gobblerExecutor.shutdown();

            if (ctx.cancellationRequested.get()) {
                return new DownloadResult(false, "Cancelled", null);
            }
            if (isNetfreeBlocked.get()) {
                return new DownloadResult(false, "Blocked by NetFree", null);
            }
            if (exitCode == 0) {
                return new DownloadResult(true, null, finalFileName.get());
            }

            return new DownloadResult(false, errorOutput.toString(), null);

        } catch (Exception e) {
            return new DownloadResult(false, e.getMessage(), null);
        } finally {
            ctx.process = null;
            if (cookiePath != null) {
                try {
                    Files.deleteIfExists(cookiePath);
                } catch (IOException e) {
                    logger.warn("Failed to delete temporary cookies file {}", cookiePath, e);
                }
            }
        }
    }

    private static void sendAdvancedMessage(Session session, DownloadMessage message, String downloadId) {
        message.setDownloadId(downloadId);
        sendMessage(session, message);
    }

    public static class SubsOptions {

        public final String lang;
        public final String type;

        public SubsOptions(String lang, String type) {
            this.lang = (lang == null || lang.trim().isEmpty()) ? "he" : lang.trim();
            this.type = (type == null || type.trim().isEmpty()) ? "embed" : type;
        }
    }

    private static String fetchSubtitlesIntoDir(String youtubeUrl, String directUrl, String customTitle, Path tempDir, String proxyUrl, SubsOptions subs, Consumer<Process> processRegister) {
        if (subs == null || subs.lang == null || subs.lang.trim().isEmpty()) {
            return "No language selected";
        }
        try {
            String subLangArg = subs.lang;
            if (subLangArg.equalsIgnoreCase("he") || subLangArg.equalsIgnoreCase("iw")) {
                subLangArg = "he,iw,.*-he,he-.*";
            } else if (subLangArg.equalsIgnoreCase("en")) {
                subLangArg = "en,.*-en,en-.*";
            }
            List<String> command = new ArrayList<>();
            command.add(PathUtils.getBinDirectory().resolve("yt-dlp.exe").toString());
            command.add("--skip-download");
            command.add("--write-subs");
            command.add("--write-auto-subs");
            command.add("--sub-langs");
            command.add(subLangArg);
            command.add("--convert-subs");
            command.add("srt");
            command.add("--encoding");
            command.add("utf-8");
            if (proxyUrl != null && !proxyUrl.isEmpty()) {
                command.add("--proxy");
                command.add(proxyUrl);
            }
            command.add("--no-check-certificates");
            command.add("--socket-timeout");
            command.add("20");
            command.add("--retries");
            command.add("5");

            Path jsRuntime = PathUtils.getBinDirectory().resolve("qjs.exe");
            if (Files.exists(jsRuntime)) {
                command.add("--js-runtimes");
                command.add("quickjs:" + jsRuntime.toString());
            }

            String outputTemplate = "%(title)s.%(ext)s";
            if (customTitle != null && !customTitle.trim().isEmpty()) {
                outputTemplate = customTitle.replaceAll("[\\\\/:*?\"<>|]", "_") + ".%(ext)s";
            }
            command.add("--output");
            command.add(outputTemplate);
            command.add("-P");
            command.add(tempDir.toString());

            if (directUrl != null && !directUrl.trim().isEmpty()) {
                command.add(directUrl);
            } else {
                command.add(youtubeUrl);
            }

            StringBuilder outputLog = new StringBuilder();
            logger.info("Fetching subtitles separately (lang={})", subLangArg);
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            if (processRegister != null) {
                processRegister.accept(process);
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    logger.info("subs-dl: {}", line);
                    outputLog.append(line).append("\n");
                }
            }
            int exit = process.waitFor();

            boolean hasSubs = false;
            try (java.util.stream.Stream<Path> stream = Files.list(tempDir)) {
                hasSubs = stream.anyMatch(p -> {
                    String n = p.getFileName().toString().toLowerCase();
                    return n.endsWith(".srt") || n.endsWith(".vtt") || n.endsWith(".ass");
                });
            } catch (Exception ignored) {
            }

            if (exit != 0 || !hasSubs) {
                logger.warn("Subtitle download exited with {} or no files found.", exit);
                return outputLog.length() > 0 ? outputLog.toString().trim() : "Unknown error: No subtitle files found.";
            }
            return null;
        } catch (Exception e) {
            logger.warn("Separate subtitle download failed (non-fatal)", e);
            return e.getMessage();
        }
    }

    private static void burnSubtitles(Path tempDir, Consumer<Process> processRegister) {
        try {
            Path video = null;
            Path sub = null;
            try (Stream<Path> stream = Files.list(tempDir)) {
                List<Path> files = stream.sorted().collect(java.util.stream.Collectors.toList());
                for (Path p : files) {
                    String n = p.getFileName().toString().toLowerCase();
                    if (video == null && (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm"))) {
                        video = p;
                    }
                    if (sub == null && (n.endsWith(".srt") || n.endsWith(".vtt") || n.endsWith(".ass"))) {
                        sub = p;
                    }
                }
            }

            if (video == null || sub == null) {
                logger.warn("Burn skipped: missing video or subtitle file in {}", tempDir);
                return;
            }

            Path safeSub = tempDir.resolve("burn_input.srt");
            Files.move(sub, safeSub, StandardCopyOption.REPLACE_EXISTING);

            String videoName = video.getFileName().toString();
            String baseName = videoName;
            int dot = videoName.lastIndexOf('.');
            if (dot > 0) {
                baseName = videoName.substring(0, dot);
            }
            Path outFile = tempDir.resolve("burn_output.mp4");

            List<String> cmd = new ArrayList<>();
            cmd.add(PathUtils.getBinDirectory().resolve("ffmpeg.exe").toString());
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(videoName);
            cmd.add("-vf");
            cmd.add("subtitles=burn_input.srt");
            cmd.add("-c:a");
            cmd.add("copy");
            cmd.add("-preset");
            cmd.add("ultrafast");
            cmd.add(outFile.getFileName().toString());

            logger.info("Burning subtitles into video: {}", videoName);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(tempDir.toFile());
            pb.redirectErrorStream(true);
            Process process = pb.start();
            if (processRegister != null) {
                processRegister.accept(process);
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    logger.info("ffmpeg-burn: {}", line);
                }
            }
            int exitCode = process.waitFor();
            Files.deleteIfExists(safeSub);

            if (exitCode == 0 && Files.exists(outFile)) {
                Files.deleteIfExists(video);
                Path finalVideo = tempDir.resolve(baseName + ".mp4");
                Files.move(outFile, finalVideo, StandardCopyOption.REPLACE_EXISTING);
                logger.info("Subtitles burned successfully into {}", finalVideo.getFileName());
            } else {
                logger.error("Subtitle burn failed (exit code {}). Keeping original video.", exitCode);
                Files.deleteIfExists(outFile);
            }
        } catch (Exception e) {
            logger.error("Error while burning subtitles", e);
        }
    }

    private static void embedSubtitles(Path tempDir, Consumer<Process> processRegister) {
        try {
            Path video = null;
            Path sub = null;
            try (Stream<Path> stream = Files.list(tempDir)) {
                List<Path> files = stream.sorted().collect(java.util.stream.Collectors.toList());
                for (Path p : files) {
                    String n = p.getFileName().toString().toLowerCase();
                    if (video == null && (n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".webm"))) {
                        video = p;
                    }
                    if (sub == null && (n.endsWith(".srt") || n.endsWith(".vtt") || n.endsWith(".ass"))) {
                        sub = p;
                    }
                }
            }

            if (video == null || sub == null) {
                logger.warn("Embed skipped: missing video or subtitle file in {}", tempDir);
                return;
            }

            String videoName = video.getFileName().toString();
            String subName = sub.getFileName().toString();
            String baseName = videoName;
            int dot = videoName.lastIndexOf('.');
            if (dot > 0) {
                baseName = videoName.substring(0, dot);
            }

            Path outVideo = tempDir.resolve("embed_output.mp4");

            List<String> cmd = new ArrayList<>();
            cmd.add(PathUtils.getBinDirectory().resolve("ffmpeg.exe").toString());
            cmd.add("-y");
            cmd.add("-i");
            cmd.add(videoName);
            cmd.add("-i");
            cmd.add(subName);
            cmd.add("-c");
            cmd.add("copy");
            if (videoName.endsWith(".mp4")) {
                cmd.add("-c:s");
                cmd.add("mov_text");
            } else {
                cmd.add("-c:s");
                cmd.add("srt");
            }

            cmd.add(outVideo.getFileName().toString());

            logger.info("Embedding subtitles into video: {}", videoName);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(tempDir.toFile());
            pb.redirectErrorStream(true);
            Process process = pb.start();
            if (processRegister != null) {
                processRegister.accept(process);
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    logger.info("ffmpeg-embed: {}", line);
                }
            }
            int exitCode = process.waitFor();

            if (exitCode == 0 && Files.exists(outVideo)) {
                Files.deleteIfExists(video);
                Files.deleteIfExists(sub);
                Path finalVideo = tempDir.resolve(baseName + ".mp4");
                Files.move(outVideo, finalVideo, StandardCopyOption.REPLACE_EXISTING);
                logger.info("Subtitles embedded successfully.");
            } else {
                logger.error("Subtitle embed failed (exit code {}). Keeping original files.", exitCode);
                Files.deleteIfExists(outVideo);
            }
        } catch (Exception e) {
            logger.error("Error while embedding subtitles", e);
        }
    }

    public static void fetchAvailableSubtitles(String url, boolean isNetfree, Session session) {
        Thread probeThread = new Thread(() -> {
            String jsonMsg;
            try {
                List<String> proxies = new ArrayList<>();
                if (isNetfree) {
                    proxies.add("http://8.8.8.8:80");
                    proxies.add("http://1.1.1.1:80");
                } else {
                    proxies.add(null);
                }

                String jsonStr = null;
                for (String proxy : proxies) {
                    String out = runSubtitleProbe(url, proxy);
                    if (out != null && out.trim().startsWith("{")) {
                        jsonStr = out;
                        break;
                    }
                }

                ObjectNode response = objectMapper.createObjectNode();
                response.put("type", "subtitles_list");
                response.put("url", url);
                ArrayNode manualArr = objectMapper.createArrayNode();
                boolean hasAnySubs = false;

                if (jsonStr != null) {
                    JsonNode root = objectMapper.readTree(jsonStr);
                    JsonNode subsNode = root.get("subtitles");
                    JsonNode autoNode = root.get("automatic_captions");
                    if (subsNode != null && subsNode.isObject()) {
                        java.util.Iterator<String> it = subsNode.fieldNames();
                        while (it.hasNext()) {
                            if (!it.next().toLowerCase().startsWith("live_chat")) {
                                hasAnySubs = true;
                                break;
                            }
                        }
                    }
                    if (!hasAnySubs && autoNode != null && autoNode.isObject()) {
                        java.util.Iterator<String> it = autoNode.fieldNames();
                        while (it.hasNext()) {
                            if (!it.next().toLowerCase().startsWith("live_chat")) {
                                hasAnySubs = true;
                                break;
                            }
                        }
                    }
                    if (subsNode != null && subsNode.isObject()) {
                        java.util.Iterator<String> it = subsNode.fieldNames();
                        while (it.hasNext()) {
                            String lang = it.next();
                            if (lang == null || lang.toLowerCase().startsWith("live_chat")) {
                                continue;
                            }
                            String name = lang;
                            JsonNode tracks = subsNode.get(lang);
                            if (tracks != null && tracks.isArray() && tracks.size() > 0) {
                                JsonNode first = tracks.get(0);
                                if (first.has("name")) {
                                    name = first.get("name").asText(lang);
                                }
                            }
                            ObjectNode item = objectMapper.createObjectNode();
                            item.put("code", lang);
                            item.put("name", name);
                            manualArr.add(item);
                        }
                    }
                }
                response.set("manual", manualArr);
                response.put("hasAnySubs", hasAnySubs);
                jsonMsg = objectMapper.writeValueAsString(response);
            } catch (Exception e) {
                logger.error("Failed to fetch available subtitles for {}", url, e);
                try {
                    ObjectNode err = objectMapper.createObjectNode();
                    err.put("type", "subtitles_list");
                    err.put("url", url);
                    err.set("manual", objectMapper.createArrayNode());
                    jsonMsg = objectMapper.writeValueAsString(err);
                } catch (Exception ignored) {
                    return;
                }
            }

            try {
                if (session != null && session.isOpen()) {
                    session.getRemote().sendString(jsonMsg);
                }
            } catch (Exception e) {
                logger.warn("Failed to send subtitles_list message", e);
            }
        });
        probeThread.setName("subs-probe");
        probeThread.setDaemon(true);
        probeThread.start();
    }

    private static String runSubtitleProbe(String url, String proxyUrl) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(PathUtils.getBinDirectory().resolve("yt-dlp.exe").toString());
            cmd.add("--dump-single-json");
            cmd.add("--no-download");
            cmd.add("--no-warnings");
            cmd.add("--no-playlist");
            cmd.add("--encoding");
            cmd.add("utf-8");
            if (proxyUrl != null && !proxyUrl.isEmpty()) {
                cmd.add("--proxy");
                cmd.add(proxyUrl);
            }
            cmd.add("--no-check-certificates");
            cmd.add("--socket-timeout");
            cmd.add("20");
            cmd.add("--retries");
            cmd.add("3");
            cmd.add("--fragment-retries");
            cmd.add("3");

            Path jsRuntime = PathUtils.getBinDirectory().resolve("qjs.exe");
            if (Files.exists(jsRuntime)) {
                cmd.add("--js-runtimes");
                cmd.add("quickjs:" + jsRuntime.toString());
            }
            cmd.add(url);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process process = pb.start();

            StringBuilder jsonOut = new StringBuilder();
            StreamGobbler outGobbler = new StreamGobbler(process.getInputStream(), jsonOut::append);
            StreamGobbler errGobbler = new StreamGobbler(process.getErrorStream(), line -> {
                if (!line.startsWith("[debug]")) {
                    logger.info("subs-probe: {}", line);
                }
            });
            ExecutorService gobblerExecutor = Executors.newFixedThreadPool(2);
            gobblerExecutor.submit(outGobbler);
            gobblerExecutor.submit(errGobbler);
            int exitCode = process.waitFor();
            gobblerExecutor.shutdown();
            gobblerExecutor.awaitTermination(10, TimeUnit.SECONDS);

            if (exitCode == 0 && jsonOut.length() > 0) {
                return jsonOut.toString();
            }
            return null;
        } catch (Exception e) {
            logger.warn("Subtitle probe attempt failed (proxy={})", proxyUrl, e);
            return null;
        }
    }

private static class AdvancedContext {

        volatile Process process = null;
        final AtomicBoolean cancellationRequested = new AtomicBoolean(false);
        final AtomicBoolean pauseRequested = new AtomicBoolean(false);
        Path tempDir = null;

        
        String downloadId;
        String url;
        String directUrl;   
        String customTitle; 
        String customThumbnail; 
        String formatId;        String destinationPath;
        boolean isNetfree;
        boolean isVideo;
        String playlistTitle;
        String qualityText;
        String cookies;
        SubsOptions subs;
        String title;
        String thumbnail;
        volatile String currentState = "requesting";
        volatile String lastPercent = "0";
        volatile String lastSpeed = "--";
        final long creationTime = System.currentTimeMillis();

    }

    private static class StreamGobbler implements Runnable {

        private final BufferedReader reader;
        private final Consumer<String> consumer;

        public StreamGobbler(java.io.InputStream inputStream, Consumer<String> consumer) {
            this.reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
            this.consumer = consumer;
        }

        @Override
        public void run() {
            try {
                reader.lines().forEach(consumer);
            } catch (Exception e) {
                logger.warn("StreamGobbler interrupted, likely due to process cancellation.");
            }
        }
    }

    private static class DownloadResult {

        private final boolean success;
        private final String errorMessage;
        private final String finalFileName;

        public DownloadResult(boolean success, String errorMessage, String finalFileName) {
            this.success = success;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.finalFileName = finalFileName;
        }

        public boolean isSuccess() {
            return success;
        }

        public String getErrorMessage() {
            return errorMessage;
        }

        public String getFinalFileName() {
            return finalFileName;
        }
    }
}
