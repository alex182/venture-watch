package com.venturewatch.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecTest {
    private val samples: List<WatchMessage> = listOf(
        Hello(1, v = 1, name = "Venture Phone", caps = listOf("notify", "lights")),
        Notify(
            2,
            title = "Door",
            body = "Front door opened",
            prio = Notify.PRIO_URGENT,
            tag = "door",
            ts = 1_765_200_000
        ),
        Notify(3, title = "No tag", body = "", prio = Notify.PRIO_SILENT, ts = 0),
        NotifyClear(4, tag = "door"),
        Entities(
            5,
            listOf(EntityInfo("light.kitchen", "Kitchen", dim = true), EntityInfo("light.porch", "Porch", dim = false))
        ),
        StateUpdate(6, eid = "light.kitchen", on = true, bri = 40),
        StateUpdate(7, eid = "light.porch", on = false),
        Entities(14, listOf(EntityInfo("lock.front_door", "Front Door", EntityInfo.KIND_LOCK, dim = false))),
        StateUpdate(15, eid = "lock.front_door", on = true, st = StateUpdate.LOCK_LOCKED),
        StateUpdate(16, eid = "lock.front_door", on = false, st = StateUpdate.LOCK_JAMMED),
        Ack(17, ack = 16, ok = false, err = Ack.ERR_NOT_ALLOWED),
        Command(8, eid = "light.kitchen", op = CommandOp.Toggle),
        Command(9, eid = "light.kitchen", op = CommandOp.Set, on = true, bri = 70),
        Ack(10, ack = 8, ok = true),
        Ack(11, ack = 9, ok = false, err = Ack.ERR_UNKNOWN_ENTITY),
        Time(12, epoch = 1_765_200_000, tzOffsetMin = -360),
        Ping(13),
        Pong(13),
        Hello(65535, v = 1, name = "Venture Watch")
    )

    @Test
    fun everyTypeRoundTrips() {
        val types = samples.map { it::class }.toSet()
        val all = setOf(
            Hello::class, Notify::class, NotifyClear::class, Entities::class, StateUpdate::class,
            Command::class, Ack::class, Time::class, Ping::class, Pong::class
        )
        assertEquals("a sample of every message type", all, types)
        for (msg in samples) {
            assertEquals(DecodeResult.Ok(msg), MessageCodec.decode(MessageCodec.encode(msg)))
        }
    }

    @Test
    fun weatherWireFormatAndLimits() {
        val msg = Weather(
            20,
            "Partly cloudy",
            temp = 21,
            unit = Weather.UNIT_C,
            days = listOf(WeatherDay("Today", "Rain", hi = 24, lo = 15), WeatherDay("Tue", "Sunny", hi = 20, lo = 12))
        )
        assertEquals(
            """{"t":"weather","id":20,"cond":"Partly cloudy","temp":21,"unit":"C",""" +
                """"days":[{"d":"Today","cond":"Rain","hi":24,"lo":15},""" +
                """{"d":"Tue","cond":"Sunny","hi":20,"lo":12}]}""",
            MessageCodec.encode(msg).decodeToString()
        )
        assertEquals(DecodeResult.Ok(msg), MessageCodec.decode(MessageCodec.encode(msg)))
        // Clearing: an empty cond and nothing else.
        assertEquals(
            """{"t":"weather","id":21,"cond":"","unit":"C","days":[]}""",
            MessageCodec.encode(Weather(21, "")).decodeToString()
        )
        val long = Weather(22, "Lightning and heavy rain", days = List(5) { WeatherDay("Day$it", "x") })
        val n = Limits.normalize(long) as Weather
        assertEquals(Limits.WEATHER_DAYS_MAX, n.days.size)
        assertTrue(n.cond.codePointCount(0, n.cond.length) <= Limits.WEATHER_COND_MAX)
    }

    @Test
    fun colorWireFormatAndValidation() {
        assertEquals(
            """{"t":"cmd","id":9,"eid":"light.desk","op":"set","color":"warm"}""",
            MessageCodec.encode(Command(9, "light.desk", CommandOp.Set, color = Command.COLOR_WARM)).decodeToString()
        )
        assertEquals(
            """{"t":"entities","id":3,"items":[{"eid":"light.desk","name":"Desk","kind":"light","dim":true,"ct":true,"rgb":true}]}""",
            MessageCodec.encode(
                Entities(3, listOf(EntityInfo("light.desk", "Desk", dim = true, ct = true, rgb = true)))
            )
                .decodeToString()
        )
        val bad = MessageCodec.decode(
            """{"t":"cmd","id":9,"eid":"light.desk","op":"set","color":"purple"}""".encodeToByteArray()
        )
        assertTrue(bad is DecodeResult.Error)
    }

    @Test
    fun settingsWireFormatAndRange() {
        assertEquals(
            """{"t":"settings","id":4,"wake_s":10,"lock_s":0}""",
            MessageCodec.encode(WatchSettings(4, wakeS = 10, lockS = 0)).decodeToString()
        )
        assertTrue(
            MessageCodec.decode("""{"t":"settings","id":4,"wake_s":0}""".encodeToByteArray()) is DecodeResult.Error
        )
        assertTrue(
            MessageCodec.decode(
                """{"t":"settings","id":4,"wake_s":5,"lock_s":601}""".encodeToByteArray()
            ) is DecodeResult.Error
        )
    }

    @Test
    fun lockWireFormat() {
        assertEquals(
            """{"t":"state","id":15,"eid":"lock.front_door","on":true,"st":"locked"}""",
            MessageCodec.encode(
                StateUpdate(15, "lock.front_door", on = true, st = StateUpdate.LOCK_LOCKED)
            ).decodeToString()
        )
        assertEquals(
            """{"t":"entities","id":14,"items":[{"eid":"lock.front_door","name":"Front Door","kind":"lock","dim":false}]}""",
            MessageCodec.encode(
                Entities(14, listOf(EntityInfo("lock.front_door", "Front Door", EntityInfo.KIND_LOCK, dim = false)))
            ).decodeToString()
        )
    }

    @Test
    fun wireFormatUsesShortNamesAndOmitsNulls() {
        assertEquals(
            """{"t":"state","id":7,"eid":"light.porch","on":false}""",
            MessageCodec.encode(StateUpdate(7, "light.porch", on = false)).decodeToString()
        )
        assertEquals(
            """{"t":"time","id":12,"epoch":1765200000,"tz_offset_min":-360}""",
            MessageCodec.encode(Time(12, 1_765_200_000, -360)).decodeToString()
        )
        assertEquals(
            """{"t":"cmd","id":8,"eid":"light.kitchen","op":"toggle"}""",
            MessageCodec.encode(Command(8, "light.kitchen", CommandOp.Toggle)).decodeToString()
        )
    }

    @Test
    fun unknownFieldsAreIgnoredForForwardCompatibility() {
        val r = MessageCodec.decode("""{"t":"ping","id":3,"future":[1,2]}""".encodeToByteArray())
        assertEquals(DecodeResult.Ok(Ping(3)), r)
    }

    @Test
    fun errorsCarryTheIdWhenKnown() {
        fun err(json: String) = MessageCodec.decode(json.encodeToByteArray()) as DecodeResult.Error
        assertEquals(Ack.ERR_BAD_JSON, err("""{"t":"ping",""").err)
        assertEquals(Ack.ERR_BAD_JSON, err("""[1,2]""").err)
        err("""{"t":"dance","id":5}""").let {
            assertEquals(Ack.ERR_UNKNOWN_TYPE, it.err)
            assertEquals(5, it.id)
        }
        err("""{"t":"state","id":6,"eid":"light.a"}""").let {
            assertEquals(Ack.ERR_BAD_FIELD, it.err)
            assertEquals(6, it.id)
        }
        assertEquals(Ack.ERR_BAD_FIELD, err("""{"t":"state","id":6,"eid":"light.a","on":true,"bri":101}""").err)
        assertEquals(Ack.ERR_BAD_FIELD, err("""{"t":"cmd","id":6,"eid":"light.a","op":"set"}""").err)
        assertEquals(Ack.ERR_BAD_FIELD, err("""{"t":"cmd","id":6,"eid":"light.a","op":"explode"}""").err)
        assertEquals(Ack.ERR_BAD_FIELD, err("""{"t":"ping","id":70000}""").err)
        assertEquals(Ack.ERR_BAD_FIELD, err("""{"t":"notify","id":1,"title":"a","body":"b","prio":3,"ts":0}""").err)
    }

    @Test
    fun ackIsOnlyNeededForStatefulMessages() {
        assertTrue(Notify(1, "a", "b", ts = 0).needsAck)
        assertTrue(Command(1, "light.a", CommandOp.Toggle).needsAck)
        assertFalse(Ack(1, 2, true).needsAck)
        assertFalse(Ping(1).needsAck)
        assertFalse(Pong(1).needsAck)
    }

    @Test
    fun idsWrapAtUint16() {
        val ids = MessageIds(65534)
        assertEquals(listOf(65534, 65535, 0, 1), List(4) { ids.next() })
    }
}
