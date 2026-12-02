package io.github.maximiliandelesion.healthbridge.sync

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class SyncTest {
    private val msk = ZoneOffset.ofHours(3)
    private val t0 = Instant.parse("2026-12-01T15:05:00Z")
    private val meta = SdkMapping.Meta(uid = "u-1", appId = "com.sec.android.app.shealth", device = "Galaxy Watch Ultra", offset = msk)

    private fun JsonObject.num(k: String) = this[k]!!.jsonPrimitive.content.toDouble()
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    @Test
    fun iso_has_offset() {
        assertEquals("2026-12-01T18:05:00+03:00", Iso.of(t0, msk))
        assertEquals("2026-12-01T18:05:00.123+03:00", Iso.of(t0.plusMillis(123).plusNanos(456), msk))
    }

    @Test
    fun swim_lengths_mapped() {
        val lengths = listOf(
            SdkMapping.SwimLength(Duration.ofMillis(31_500), 18, 1, "FREESTYLE"),
            SdkMapping.SwimLength(Duration.ofSeconds(40), 12, 1, "BREASTSTROKE"),
            SdkMapping.SwimLength(Duration.ofSeconds(45), 0, 1, "KICK_BOARD"),
            SdkMapping.SwimLength(Duration.ofSeconds(30), 17, 1, "UNDEFINED"),
        )
        val e = SdkMapping.Exercise(
            meta = meta, sport = "POOL_SWIMMING", start = t0, end = t0.plusSeconds(1800), duration = Duration.ofSeconds(1700),
            distanceM = 100f, energyKcal = 210.5f, meanHr = 128f,
            swim = SdkMapping.Swim(25, "meter", 100f, Duration.ofSeconds(147), lengths),
            heartRateLog = listOf(t0 to 110f, t0.plusSeconds(10) to 0f, t0.plusSeconds(20) to 121f),
        )
        val out = Collected()
        SdkMapping.exercise(e, out)
        val r = out.records.single()
        assertEquals("samsung_sdk", r.source)
        assertEquals("exercise_session", r.type)
        assertEquals("u-1", r.id)
        assertEquals("2026-12-01T18:05:00+03:00", r.start)
        assertEquals("com.sec.android.app.shealth", r.originApp)
        assertEquals("pool_swimming", r.values.str("sport"))
        assertEquals(1700.0, r.values.num("duration_s"), 0.0)
        val swim = r.values["swim"]!!.jsonObject
        assertEquals(25.0, swim.num("pool_length_m"), 0.0)
        assertEquals("meter", swim.str("pool_length_unit"))
        assertEquals(4, swim["lengths"]!!.jsonPrimitive.int)
        assertEquals(147.0, swim.num("duration_s"), 0.0)
        val laps = r.values["laps"]!!.jsonArray.map { it.jsonObject }
        assertEquals(4, laps.size)
        assertEquals(1, laps[0]["index"]!!.jsonPrimitive.int)
        assertEquals(31.5, laps[0].num("duration_s"), 0.0)
        assertEquals(18, laps[0]["strokes"]!!.jsonPrimitive.int)
        assertEquals("freestyle", laps[0].str("stroke"))
        assertEquals("breaststroke", laps[1].str("stroke"))
        assertEquals("kickboard", laps[2].str("stroke"))
        assertNull(laps[3].str("stroke"))
        assertEquals(25.0, laps[3].num("distance_m"), 0.0)
        assertTrue(laps.none { "start" in it })
        // пульс тренировки — ряд с ref = id тренировки, нулевые значения отброшены
        val s = out.series().single()
        assertEquals("exercise_heart_rate", s.type)
        assertEquals("u-1", s.ref)
        assertEquals(2, s.points.size)
    }

    @Test
    fun yards_and_second_session_id() {
        assertEquals(22.86, SdkMapping.poolLengthM(25, "yard"), 1e-9)
        assertEquals(25.0, SdkMapping.poolLengthM(25, "METER"), 1e-9)
        assertEquals("u-1", SdkMapping.sessionId("u-1", 0))
        assertEquals("u-1#2", SdkMapping.sessionId("u-1", 1))
        val out = Collected()
        SdkMapping.exercise(SdkMapping.Exercise(meta = meta, index = 1, sport = "RUNNING", start = t0, end = t0.plusSeconds(60)), out)
        assertEquals("u-1#2", out.records.single().id)
        assertFalse("swim" in out.records.single().values)
    }

    @Test
    fun swim_without_lengths_has_only_totals() {
        val out = Collected()
        SdkMapping.exercise(
            SdkMapping.Exercise(meta = meta, sport = "POOL_SWIMMING", start = t0, end = t0.plusSeconds(600),
                swim = SdkMapping.Swim(50, "meter", 1000f, null, emptyList())), out,
        )
        val v = out.records.single().values
        assertNotNull(v["swim"])
        assertFalse("laps" in v)
    }

    @Test
    fun sleep_stages() {
        val a = t0
        val stages = listOf(
            SdkMapping.Stage(a.plusSeconds(1800), a.plusSeconds(3600), "DEEP"),
            SdkMapping.Stage(a, a.plusSeconds(1800), "LIGHT"),
            SdkMapping.Stage(a.plusSeconds(3600), a.plusSeconds(4200), "REM"),
            SdkMapping.Stage(a.plusSeconds(4200), a.plusSeconds(4500), "AWAKE"),
            SdkMapping.Stage(a.plusSeconds(4500), a.plusSeconds(4600), "UNDEFINED"),
        )
        val r = SdkMapping.sleep(SdkMapping.Sleep(meta, 0, a, a.plusSeconds(4600), Duration.ofSeconds(4600), stages, score = 81))
        assertEquals("sleep_session", r.type)
        assertEquals(1800.0, r.values.num("deep_s"), 0.0)
        assertEquals(1800.0, r.values.num("light_s"), 0.0)
        assertEquals(600.0, r.values.num("rem_s"), 0.0)
        assertEquals(300.0, r.values.num("awake_s"), 0.0)
        assertEquals(81, r.values["sleep_score"]!!.jsonPrimitive.int)
        val st = r.values["stages"]!!.jsonArray
        assertEquals(4, st.size)
        assertEquals("light", st[0].jsonObject.str("stage")) // по времени
    }

    @Test
    fun daily_record() {
        val r = SdkMapping.daily("steps", LocalDate.of(2026, 12, 1), ZoneId.of("Europe/Moscow"), values { num("count", 9000L) })
        assertEquals("daily:2026-12-01", r.id)
        assertEquals("2026-12-01T00:00:00+03:00", r.start)
        assertEquals("2026-12-02T00:00:00+03:00", r.end)
    }

    @Test
    fun values_skip_null_and_nan() {
        val v = values {
            num("a", null)
            num("b", Float.NaN)
            num("c", 1.23456f)
            str("d", "")
            num("e", 5)
        }
        assertEquals(setOf("c", "e"), v.keys)
        assertEquals(1.235, v.num("c"), 0.0)
    }

    @Test
    fun batches_split_by_protocol_limits() {
        val c = Collected()
        repeat(1201) { c.add(SdkMapping.record(meta, "floors_climbed", "id$it", t0, null, values { num("floors", 1) })) }
        repeat(45_000) { c.point("heart_rate", "samsung_sdk", null, "bpm", Iso.of(t0.plusSeconds(it.toLong()), msk), 60) }
        repeat(10) { c.point("oxygen_saturation", "samsung_sdk", null, "pct", Iso.of(t0.plusSeconds(it.toLong()), msk), 97) }
        val b = SyncEngine.batches(c, "dev")
        val recordBatches = b.filter { it.records.isNotEmpty() }
        assertEquals(listOf(500, 500, 201), recordBatches.map { it.records.size })
        val seriesBatches = b.filter { it.series.isNotEmpty() }
        assertTrue(seriesBatches.all { it.records.isEmpty() && it.series.sumOf { s -> s.points.size } <= 20_000 })
        assertEquals(45_010, seriesBatches.sumOf { it.series.sumOf { s -> s.points.size } })
        assertEquals(b.size, b.map { it.batchId }.toSet().size)
        // JSON по протоколу: null-поля не пишутся
        val json = ProtocolJson.encodeToString(recordBatches[0])
        assertTrue(json.contains("\"batch_id\"") && json.contains("\"origin_app\"") && !json.contains("\"end\":null"))
    }

    @Test
    fun deletions_and_present_go_after_records() {
        val c = Collected()
        c.add(SdkMapping.record(meta, "floors_climbed", "id1", t0, null, values { num("floors", 1) }))
        repeat(5001) { c.deleted += DeletedItem("samsung_sdk", "exercise_session", "u$it") }
        c.present += PresentItem("samsung_sdk", "floors_climbed", Iso.of(t0, msk), Iso.of(t0.plusSeconds(60), msk), listOf("id1"))
        val b = SyncEngine.batches(c, "dev")
        assertEquals(4, b.size)
        assertEquals(1, b[0].records.size)
        assertEquals(listOf(5000, 1), b.subList(1, 3).map { it.deleted.size })
        assertTrue(b.subList(1, 3).all { it.records.isEmpty() && it.present.isEmpty() })
        assertEquals(listOf("id1"), b[3].present.single().ids)
        val json = ProtocolJson.encodeToString(b[3])
        assertTrue(json.contains("\"present\":[{\"source\":\"samsung_sdk\",\"type\":\"floors_climbed\""))
        val r = ProtocolJson.decodeFromString<BatchResult>("""{"batch_id":"x","accepted":0,"deleted":2,"deleted_unknown":1,"errors":[],"extra":1}""")
        assertEquals(2, r.deleted)
        assertEquals(1, r.deletedUnknown)
    }

    @Test
    fun old_receiver_is_detectable() {
        // Приёмник до удалений: в hello нет features, в ответе на пакет нет поля deleted.
        val oldHello = ProtocolJson.decodeFromString<HelloResponse>("""{"proto":1,"server":"healthbridge","version":"0.1.0","name":"PC","paired":true}""")
        assertTrue(oldHello.features.isEmpty())
        val newHello = ProtocolJson.decodeFromString<HelloResponse>("""{"proto":1,"version":"0.2.0","features":["deleted","present"]}""")
        assertTrue(SyncEngine.FEATURE_DELETED in newHello.features && SyncEngine.FEATURE_PRESENT in newHello.features)
        assertNull(ProtocolJson.decodeFromString<BatchResult>("""{"batch_id":"x","accepted":1,"duplicates":0,"rejected":0,"errors":[]}""").deleted)
        val r = ProtocolJson.decodeFromString<BatchResult>("""{"batch_id":"x","deleted":0,"present":1,"present_refused":0}""")
        assertEquals(0, r.deleted)
        assertEquals(1, r.present)
    }

    @Test
    fun record_kinds_have_types() {
        assertEquals("exercise_session", SdkKind.EXERCISE.recordType)
        assertNull(SdkKind.HEART_RATE.recordType)
        assertNull(SdkKind.STEPS.recordType)
        // id удаления SDK (uid) совпадает с id записи первой сессии на ПК
        val out = Collected()
        SdkMapping.exercise(SdkMapping.Exercise(meta = meta, sport = "RUNNING", start = t0, end = t0.plusSeconds(60)), out)
        assertEquals(meta.uid, out.records.single().id)
        assertEquals(meta.uid, SdkMapping.record(meta, "hydration", t0, null, values { num("volume_ml", 250) }).id)
    }

    @Test
    fun pair_link_parsed() {
        val fp = "ab".repeat(32)
        val l = PairLink.parse("healthbridge://pair?h=192.168.1.20&p=8765&fp=$fp&k=K7M2QX9P&n=DESKTOP%20X")!!
        assertEquals("192.168.1.20", l.host)
        assertEquals(8765, l.port)
        assertEquals(fp, l.fp)
        assertEquals("K7M2QX9P", l.key)
        assertEquals("DESKTOP X", l.name)
        assertNull(PairLink.parse("192.168.1.20"))
        assertNull(PairLink.parse("healthbridge://pair?h=1.2.3.4&fp=zz")!!.fp)
        assertEquals("abab abab", PcClient.groupFingerprint("ABABABAB"))
    }

    @Test
    fun gzip_roundtrip() {
        val data = ByteArray(100_000) { (it % 7).toByte() }
        val z = PcClient.gzip(data)
        assertTrue(z.size < data.size)
        assertEquals(data.toList(), java.util.zip.GZIPInputStream(z.inputStream()).readBytes().toList())
    }
}
