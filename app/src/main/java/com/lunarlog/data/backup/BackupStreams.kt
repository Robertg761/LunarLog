package com.lunarlog.data.backup

import com.google.gson.Gson
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Public v2/v3 JSON. Enforce limits before allocating DTOs or opening an export destination. */
internal object BackupStreams {
    const val MAX_BYTES = 32L * 1024 * 1024
    const val MAX_RECORDS = 250_000
    private val gson = Gson()

    fun recordCount(payload: BackupPayloadV2): Int = with(payload.data) {
        cycles.size + dailyLogs.size + logEntries.size + medications.size + medicationLogs.size + symptomDefinitions.size
    }

    fun stage(input: InputStream, file: File) {
        file.outputStream().use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var bytes = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                bytes += count
                require(bytes <= MAX_BYTES) { "Backup exceeds 32 MiB" }
                output.write(buffer, 0, count)
            }
        }
    }

    // Read only the envelope and array lengths first. Never materialize a second JSON tree.
    fun version(file: File): Int = JsonReader(file.bufferedReader()).use { reader ->
        var version = 1
        var records = 0
        val keys = mutableSetOf<String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(keys.add(key)) { "Duplicate backup field" }
            when (key) {
                "version" -> version = reader.nextInt()
                "data" -> {
                    val tables = mutableSetOf<String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(tables.add(name)) { "Duplicate table" }
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                require(++records <= MAX_RECORDS) { "Backup exceeds 250,000 records" }
                                reader.skipValue()
                            }
                            reader.endArray()
                        } else reader.skipValue()
                    }
                    reader.endObject()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after backup" }
        version
    }

    fun read(file: File): BackupPayloadV2 = file.bufferedReader().use {
        gson.fromJson(it, BackupPayloadV2::class.java)
    }

    fun write(payload: BackupPayloadV2, stream: OutputStream) {
        val writer = stream.bufferedWriter()
        gson.toJson(payload, writer)
        writer.flush()
    }

    fun measure(payload: BackupPayloadV2): Long {
        var bytes = 0L
        write(payload, object : OutputStream() {
            override fun write(b: Int) { bytes++ }
            override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
        })
        return bytes
    }
}
