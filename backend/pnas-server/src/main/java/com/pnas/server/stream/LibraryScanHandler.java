package com.pnas.server.stream;

import com.pnas.server.job.JobHandler;
import com.pnas.server.job.domain.Job;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

@Component
public class LibraryScanHandler implements JobHandler {

    static final String TYPE = "library.scan";
    static final String LIBRARY_ID = "libraryId";

    private final LibraryService libraries;

    LibraryScanHandler(LibraryService libraries) {
        this.libraries = libraries;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Map<String, Object> run(Job job) {
        return libraries.scan(UUID.fromString((String) job.getPayload().get(LIBRARY_ID)));
    }
}
