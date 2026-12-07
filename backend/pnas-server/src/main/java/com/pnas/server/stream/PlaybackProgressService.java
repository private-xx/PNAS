package com.pnas.server.stream;

import com.pnas.common.error.ErrorCode;
import com.pnas.server.auth.SessionPrincipal;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.stream.domain.PlaybackProgress;
import com.pnas.server.stream.domain.PlaybackProgressId;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PlaybackProgressService {

    public record Progress(double positionSec, Double durationSec, boolean completed) {
        static final Progress DEFAULT = new Progress(0, null, false);

        static Progress from(PlaybackProgress row) {
            return new Progress(row.getPositionSec(), row.getDurationSec(), row.isCompleted());
        }
    }

    private final StreamNodeAccess access;
    private final PlaybackProgressRepository progress;

    PlaybackProgressService(StreamNodeAccess access, PlaybackProgressRepository progress) {
        this.access = access;
        this.progress = progress;
    }

    @Transactional(readOnly = true)
    public Progress get(SessionPrincipal me, UUID nodeId) {
        access.requireReadableFile(me, nodeId, null);
        return progress.findById(new PlaybackProgressId(me.userId(), nodeId))
            .map(Progress::from).orElse(Progress.DEFAULT);
    }

    @Transactional
    public Progress save(SessionPrincipal me, UUID nodeId, double positionSec, Double durationSec, Boolean completed) {
        access.requireReadableFile(me, nodeId, null);
        if (!validTime(positionSec) || (durationSec != null && !validTime(durationSec))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, HttpStatus.BAD_REQUEST, "播放位置和时长须为非负有限值");
        }
        boolean finished = Boolean.TRUE.equals(completed);
        progress.upsert(me.userId(), nodeId, positionSec, durationSec, finished);
        return new Progress(positionSec, durationSec, finished);
    }

    private static boolean validTime(double value) {
        return Double.isFinite(value) && value >= 0;
    }
}
