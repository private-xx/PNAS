package com.pnas.server.stream;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public interface TranscodeEngine {

    record ProbeResult(String formatName, String videoCodec, String audioCodec, Integer width, Integer height,
                       Long durationMs) {}

    ProbeResult probe(Path inputFile) throws IOException;

    boolean isDirectPlayable(ProbeResult probe, String filename);

    /** Writes a complete VOD bundle to an empty staging directory and returns its profiles in playlist order. */
    List<String> transcodeHls(Path inputFile, Path stagingDir, ProbeResult probe, int segmentSeconds) throws IOException;
}
