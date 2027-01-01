package io.github.kishore2494.dailypulse;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Writes recordings down with Daylog closed (build 136). Android gives a job about ten minutes and may stop it any time: the work goes on where it was. */
public class SpeechJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters p) {
        if (SpeechStore.next(this) == null || !SpeechStore.ready(this, SpeechStore.set(this))) return false;
        SpeechWork.start(this, "job", () -> jobFinished(p, SpeechStore.next(this) != null));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        SpeechWork.stop("job");
        return SpeechStore.next(this) != null;
    }
}
