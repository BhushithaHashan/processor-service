package com.springclone.processingservice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.HttpMethod;
import com.google.cloud.storage.Storage;
import com.springclone.processingservice.dto.ProcessRequest;
import com.springclone.processingservice.dto.ProcessResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
public class ProcessingService {

    private static final Logger log = LoggerFactory.getLogger(ProcessingService.class);

    private final Storage storage;
    private final ObjectMapper objectMapper;

    @Value("${app.processing.ytdlp-path:yt-dlp}")
    private String ytdlpPath;

    @Value("${app.processing.temp-dir:/tmp/processing}")
    private String tempDir;

    @Value("${app.storage.bucket-name}")
    private String bucketName;

    @Value("${app.storage.public-read:true}")
    private boolean publicRead;

    public ProcessingService(Storage storage, ObjectMapper objectMapper) {
        this.storage = storage;
        this.objectMapper = objectMapper;
    }

    public ProcessResponse process(ProcessRequest request) {
        Path tempPath = Paths.get(tempDir);
        try {
            Files.createDirectories(tempPath);
        } catch (Exception e) {
            throw new RuntimeException("Failed to create temporary directory: " + tempDir, e);
        }

        ProcessResponseMetadata metadata = fetchMetadata(request.youtubeUrl());

        Path targetMp3File = tempPath.resolve(request.videoId() + ".mp3");
        downloadAndConvert(request.youtubeUrl(), tempPath.toString(), request.videoId());

        // Verify the file actually exists where expected before uploading. yt-dlp's -o
        // template controls the base name, but if format/extension resolution goes
        // sideways this avoids a confusing FileNotFoundException deep in the GCS upload.
        if (!Files.exists(targetMp3File) || !Files.isRegularFile(targetMp3File)) {
            throw new RuntimeException(
                "Expected output file not found after yt-dlp conversion: " + targetMp3File +
                ". yt-dlp may have produced a differently named or differently extensioned file."
            );
        }

        String fileUrl;
        try {
            fileUrl = uploadToGcs(request.videoId(), targetMp3File);
        } finally {
            try {
                Files.deleteIfExists(targetMp3File);
            } catch (Exception ex) {
                log.warn("Failed to delete local temp file: {}", targetMp3File, ex);
            }
        }

        return new ProcessResponse(
            fileUrl,
            metadata.title(),
            metadata.channel(),
            metadata.durationSeconds(),
            metadata.thumbnailUrl()
        );
    }

    private ProcessResponseMetadata fetchMetadata(String youtubeUrl) {
        ProcessBuilder pb = new ProcessBuilder(ytdlpPath, "--dump-json", "--no-playlist", youtubeUrl);
        // Merge stderr into stdout so there is only ONE stream to drain. Reading stdout
        // to EOF and then stderr to EOF sequentially can deadlock if the child process
        // fills the OS pipe buffer on the stream not currently being read.
        pb.redirectErrorStream(true);
        try {
            Process process = pb.start();
            String output;

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                output = reader.lines().collect(Collectors.joining("\n"));
            }

            boolean finished = process.waitFor(1, TimeUnit.MINUTES);
            if (!finished || process.exitValue() != 0) {
                if (!finished) {
                    process.destroyForcibly();
                }
                throw new RuntimeException("yt-dlp metadata extraction failed. Exit code: " +
                    (finished ? process.exitValue() : "TIMEOUT") + ". Output: " + output);
            }

            // With streams merged, the --dump-json payload is the JSON-looking line in
            // the combined output; other lines may be warnings yt-dlp printed.
            String jsonLine = output.lines()
                .filter(line -> line.trim().startsWith("{"))
                .reduce((first, second) -> second) // last matching line
                .orElseThrow(() -> new RuntimeException("No JSON output found from yt-dlp. Raw output: " + output));

            JsonNode root = objectMapper.readTree(jsonLine);
            String title = root.path("title").asText("Unknown Title");

            String channel = root.path("channel").asText();
            if (channel.isBlank()) {
                channel = root.path("uploader").asText("Unknown Channel");
            }

            long durationSeconds = root.path("duration").asLong(0);
            String thumbnailUrl = root.path("thumbnail").asText("");

            return new ProcessResponseMetadata(title, channel, durationSeconds, thumbnailUrl);

        } catch (Exception e) {
            throw new RuntimeException("Failed during yt-dlp metadata extraction: " + e.getMessage(), e);
        }
    }

    private void downloadAndConvert(String youtubeUrl, String outputDir, String videoId) {
        String outputTemplate = outputDir + File.separator + videoId + ".%(ext)s";
        ProcessBuilder pb = new ProcessBuilder(
            ytdlpPath,
            "-x",
            "--audio-format", "mp3",
            "--no-playlist",
            "-o", outputTemplate,
            youtubeUrl
        );
        // Same fix: merge stderr into stdout to avoid the pipe deadlock.
        pb.redirectErrorStream(true);

        try {
            Process process = pb.start();
            String output;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                output = reader.lines().collect(Collectors.joining("\n"));
            }

            boolean finished = process.waitFor(5, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                throw new RuntimeException("yt-dlp execution timed out after 5 minutes.");
            }

            if (process.exitValue() != 0) {
                throw new RuntimeException("yt-dlp download failed with exit code " + process.exitValue() + ". Output: " + output);
            }
        } catch (Exception e) {
            throw new RuntimeException("Audio conversion error: " + e.getMessage(), e);
        }
    }

    private String uploadToGcs(String videoId, Path filePath) {
        String objectName = videoId + ".mp3";
        BlobId blobId = BlobId.of(bucketName, objectName);
        BlobInfo blobInfo = BlobInfo.newBuilder(blobId).setContentType("audio/mpeg").build();

        try {
            byte[] bytes = Files.readAllBytes(filePath);
            storage.create(blobInfo, bytes);

            if (publicRead) {
                return String.format("https://storage.googleapis.com/%s/%s", bucketName, objectName);
            } else {
                return storage.signUrl(
                    blobInfo,
                    1, TimeUnit.HOURS,
                    Storage.SignUrlOption.httpMethod(HttpMethod.GET)
                ).toString();
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to upload MP3 file to Google Cloud Storage: " + e.getMessage(), e);
        }
    }

    private record ProcessResponseMetadata(
        String title,
        String channel,
        long durationSeconds,
        String thumbnailUrl
    ) {}
}
