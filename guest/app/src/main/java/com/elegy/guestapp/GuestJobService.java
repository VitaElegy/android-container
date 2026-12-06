package com.elegy.guestapp;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

public class GuestJobService extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        Log.i("GuestApp", "GUEST_JOB_ONSTART id=" + params.getJobId());
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
