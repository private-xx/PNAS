package com.pnas.server.stream;

import com.pnas.server.stream.MetadataScraper.ScrapedMetadata;
import com.pnas.server.stream.domain.LibraryType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ManualScraperTest {

    private final MetadataScraper scraper = new ManualScraper();

    @Test
    void extractsYearsFromChineseAndEnglishMovieNames() {
        assertThat(scraper.scrape("流浪地球 (2019).mkv", LibraryType.MOVIE))
            .isEqualTo(new ScrapedMetadata("流浪地球", 2019, null, null));
        assertThat(scraper.scrape("Inception.2010.1080p.mp4", LibraryType.MOVIE))
            .isEqualTo(new ScrapedMetadata("Inception", 2010, null, null));
        assertThat(scraper.scrape("2001.A.Space.Odyssey.1968.mkv", LibraryType.MOVIE))
            .isEqualTo(new ScrapedMetadata("2001 A Space Odyssey", 1968, null, null));
    }

    @Test
    void extractsSeasonAndEpisodeIgnoringCase() {
        assertThat(scraper.scrape("权力的游戏 S01E02.mkv", LibraryType.TV))
            .isEqualTo(new ScrapedMetadata("权力的游戏", null, 1, 2));
        assertThat(scraper.scrape("Show.Name.s02e10.mp4", LibraryType.TV))
            .isEqualTo(new ScrapedMetadata("Show Name", null, 2, 10));
    }

    @Test
    void removesExtensionAndCleansOrdinaryNames() {
        assertThat(scraper.scrape("旅行_照片.一.jpg", LibraryType.PHOTO))
            .isEqualTo(new ScrapedMetadata("旅行 照片 一", null, null, null));
        assertThat(scraper.scrape("ordinary_file.name.mp4", LibraryType.MOVIE))
            .isEqualTo(new ScrapedMetadata("ordinary file name", null, null, null));
        assertThat(scraper.scrape("1917.mp4", LibraryType.MOVIE))
            .isEqualTo(new ScrapedMetadata("1917", null, null, null));
    }
}
