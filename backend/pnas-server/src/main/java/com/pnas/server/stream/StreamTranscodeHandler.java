package com.pnas.server.stream;

import com.pnas.server.job.JobHandler;
import com.pnas.server.job.domain.Job;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

@Component
public class StreamTranscodeHandler implements JobHandler {

    static final String TYPE = "stream.transcode";
    static final String NODE_ID = "nodeId";
    static final String VERSION_ID = "versionId";
    static final String FORCE = "forceTranscode";

    private final TranscodeService transcode;

    StreamTranscodeHandler(TranscodeService transcode) {
        this.transcode = transcode;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Map<String, Object> run(Job job) throws IOException {
        var payload = job.getPayload();
        UUID nodeId = UUID.fromString((String) payload.get(NODE_ID));
        UUID versionId = UUID.fromString((String) payload.get(VERSION_ID));
        boolean force = Boolean.TRUE.equals(payload.get(FORCE));
        return transcode.run(job.getId(), nodeId, versionId, force);
    }
}
