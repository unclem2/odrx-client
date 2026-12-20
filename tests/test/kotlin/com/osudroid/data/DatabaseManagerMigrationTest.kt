package com.osudroid.data

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert
import org.junit.Test
import ru.nsu.ccfit.zuev.osu.Config
import ru.nsu.ccfit.zuev.osuplus.BuildConfig

class DatabaseManagerMigrationTest {
    private val tempDir = Files.createTempDirectory("db-migration").toFile()
    private val originalCorePath = Config.getCorePath()

    @After
    fun tearDown() {
        Config.setCorePath(originalCorePath)
        tempDir.deleteRecursively()
    }

    @Test
    fun `renames the old database file to the new name`() {
        Config.setCorePath(tempDir.absolutePath + "/")
        val databases = File(tempDir, "databases").apply { mkdirs() }
        File(databases, "room-rx${BuildConfig.BUILD_TYPE}.db").writeText("data")

        DatabaseManager.migrateRenamedDatabase()

        val newFile = File(databases, "room-relax-${BuildConfig.BUILD_TYPE}.db")
        Assert.assertTrue(newFile.exists())
        Assert.assertEquals("data", newFile.readText())
        Assert.assertFalse(File(databases, "room-rx${BuildConfig.BUILD_TYPE}.db").exists())
    }

    @Test
    fun `keeps the new database when it already exists`() {
        Config.setCorePath(tempDir.absolutePath + "/")
        val databases = File(tempDir, "databases").apply { mkdirs() }
        File(databases, "room-rx${BuildConfig.BUILD_TYPE}.db").writeText("old")
        File(databases, "room-relax-${BuildConfig.BUILD_TYPE}.db").writeText("new")

        DatabaseManager.migrateRenamedDatabase()

        Assert.assertEquals("new", File(databases, "room-relax-${BuildConfig.BUILD_TYPE}.db").readText())
        Assert.assertTrue(File(databases, "room-rx${BuildConfig.BUILD_TYPE}.db").exists())
    }
}
