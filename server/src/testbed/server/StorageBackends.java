package testbed.server;

import static testbed.shared.Wire.Experiment;

final class StorageBackends {
    record Services(Store store, Inspection inspection, AutoCloseable database) implements AutoCloseable {
        @Override public void close() throws Exception { database.close(); }
    }

    private StorageBackends() {}

    static Services open(Experiment profile) {
        return switch (profile.backend()) {
            case "dolt" -> dolt(profile.id().equals("dolt-blocks"));
            case "postgres" -> postgres(profile.id().equals("postgres-blocks"));
            default -> throw new IllegalArgumentException("Unknown storage backend " + profile.backend());
        };
    }

    private static Services dolt(boolean blocks) {
        String name = blocks ? env("TESTBED_DOLT_BLOCKS_DATABASE", "mps_dolt_blocks") : env("TESTBED_DOLT_DATABASE", "mps_dolt");
        var layout = blocks ? new DoltBlockStore(blockTarget("TESTBED_DOLT_BLOCK_BYTES")) : null;
        var db = new DoltDatabase(env("TESTBED_DOLT_URL",
                "jdbc:mysql://127.0.0.1:3307/?sslMode=DISABLED&connectTimeout=5000&connectionTimeZone=UTC"),
                env("TESTBED_DOLT_USER", "root"), env("TESTBED_DOLT_PASSWORD", ""), name, blocks);
        try {
            db.migrate();
            return new Services(new DoltStore(db, layout), new DoltInspector(db), db);
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }

    private static Services postgres(boolean blocks) {
        String url = blocks ? env("TESTBED_PG_BLOCKS_URL", "jdbc:postgresql://127.0.0.1:5432/mps_testbed_blocks")
                : env("TESTBED_PG_URL", "jdbc:postgresql://127.0.0.1:5432/mps_testbed");
        String user = env("TESTBED_PG_USER", "postgres");
        String password = env("TESTBED_PG_PASSWORD", "");
        int target = blocks ? blockTarget("TESTBED_PG_BLOCK_BYTES") : BlockLayout.DEFAULT_TARGET_BYTES;
        var db = new Database(url, blocks ? env("TESTBED_PG_BLOCKS_USER", user) : user,
                blocks ? env("TESTBED_PG_BLOCKS_PASSWORD", password) : password, blocks);
        try {
            db.migrate();
            return new Services(new PostgresStore(db, target), new Inspector(db), db);
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }

    private static int blockTarget(String name) {
        int bytes = Integer.parseInt(env(name, Integer.toString(BlockLayout.DEFAULT_TARGET_BYTES)));
        if (bytes < 1) throw new IllegalArgumentException(name + " must be positive.");
        return bytes;
    }

    private static String env(String name, String fallback) { return System.getenv().getOrDefault(name, fallback); }
}
