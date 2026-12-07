package com.pnas.server.stream;

import com.pnas.server.stream.domain.LibraryType;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public class ManualScraper implements MetadataScraper {

    private static final Pattern SEPARATORS = Pattern.compile("[.\\s_]+");
    private static final Pattern EPISODE = Pattern.compile("(?i)(?:^|[.\\s_-])s([0-9]{1,3})e([0-9]{1,4})(?![0-9])");
    private static final String YEAR = "((?:18|19|20)[0-9]{2})";
    private static final Pattern PARENTHESIZED_YEAR = Pattern.compile("[（(]" + YEAR + "[）)]");
    private static final Pattern SEPARATED_YEAR = Pattern.compile("[.\\s_-]" + YEAR + "(?=$|[.\\s_-])");

    @Override
    public ScrapedMetadata scrape(String filename, LibraryType type) {
        int extension = filename.lastIndexOf('.');
        String stem = extension > 0 ? filename.substring(0, extension) : filename;
        if (type == LibraryType.TV) {
            var episode = EPISODE.matcher(stem);
            if (episode.find() && episode.start() > 0) {
                return new ScrapedMetadata(clean(stem.substring(0, episode.start())), null,
                    Integer.valueOf(episode.group(1)), Integer.valueOf(episode.group(2)));
            }
        } else if (type == LibraryType.MOVIE) {
            ScrapedMetadata movie = movie(stem, PARENTHESIZED_YEAR);
            if (movie == null) {
                movie = movie(stem, SEPARATED_YEAR);
            }
            if (movie != null) {
                return movie;
            }
        }

        String title = clean(stem);
        return new ScrapedMetadata(title.isEmpty() ? stem : title, null, null, null);
    }

    private static ScrapedMetadata movie(String stem, Pattern pattern) {
        var year = pattern.matcher(stem);
        ScrapedMetadata metadata = null;
        while (year.find()) {
            String title = clean(stem.substring(0, year.start()));
            if (!title.isEmpty()) {
                metadata = new ScrapedMetadata(title, Integer.valueOf(year.group(1)), null, null);
            }
        }
        return metadata;
    }

    private static String clean(String stem) {
        return SEPARATORS.matcher(stem).replaceAll(" ").strip();
    }
}
