package testbed.server;

import testbed.shared.Wire.MergeReport;

final class Problem extends RuntimeException {
    final int status;
    final MergeReport report;

    Problem(int status, String message) {
        this(status, message, null);
    }

    Problem(int status, String message, MergeReport report) {
        super(message);
        this.status = status;
        this.report = report;
    }

    static Problem missing(String message) { return new Problem(404, message); }
    static Problem conflict(String message) { return new Problem(409, message); }
}
