package com.mikey1201.storage;

import java.io.File;
import java.nio.file.Files;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

class SqliteStorageTest extends StorageContractTest {

    private File dataFolder;
    private SqliteStorage sqlite;

    @BeforeEach
    void setUp() throws Exception {
        dataFolder = Files.createTempDirectory("de-sqlite-contract-").toFile();
        sqlite = new SqliteStorage(dataFolder, Logger.getLogger("SqliteStorageTest"));
        sqlite.connect();
        sqlite.initialize();
    }

    @AfterEach
    void tearDown() {
        sqlite.disconnect();
        deleteRecursively(dataFolder);
    }

    @Override
    protected StorageProvider storage() {
        return sqlite;
    }

    private static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
