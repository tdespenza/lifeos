package com.lifeos.grpc.v1;

/** A bounded producer count. At the limit, additional rows may exist. */
public record DashboardCoverage(int count, boolean atLimit) {

    public static final int ROW_LIMIT = 100;

    public static DashboardCoverage sampled(int count) {
        if (count < 0 || count > ROW_LIMIT) {
            throw new IllegalArgumentException("dashboard sample is outside its bounds");
        }
        return new DashboardCoverage(count, count == ROW_LIMIT);
    }
}
