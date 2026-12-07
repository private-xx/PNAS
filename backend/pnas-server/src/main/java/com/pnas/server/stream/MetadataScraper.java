package com.pnas.server.stream;

import com.pnas.server.stream.domain.LibraryType;

public interface MetadataScraper {
    record ScrapedMetadata(String title, Integer releaseYear, Integer seasonNo, Integer episodeNo) {}

    ScrapedMetadata scrape(String filename, LibraryType type);
}
