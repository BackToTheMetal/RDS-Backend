package testbed.server;

final class ServerLimits {
    private ServerLimits() {}

    static int databasePoolSize() { return positiveInt("TESTBED_DB_POOL_SIZE", 32); }

    static int httpMaxRequests() { return positiveInt("TESTBED_HTTP_MAX_REQUESTS", 128); }

    private static int positiveInt(String name, int fallback) {
        String configured = System.getenv(name);
        if (configured == null) return fallback;
        int value;
        try {
            value = Integer.parseInt(configured.strip());
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(name + " must be a positive integer.", failure);
        }
        if (value < 1) throw new IllegalArgumentException(name + " must be a positive integer.");
        return value;
    }
}
