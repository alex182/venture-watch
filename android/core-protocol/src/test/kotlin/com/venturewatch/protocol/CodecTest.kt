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
        val long = Weather(22, "Lightning and heavy rain", days = List(9) { WeatherDay("Day$it", "x") })
        val n = Limits.normalize(long) as Weather
        assertEquals(Limits.WEATHER_DAYS_MAX, n.days.size)
        assertTrue(n.cond.codePointCount(0, n.cond.length) <= Limits.WEATHER_COND_MAX)
    }

    @Test
    fun hourlyWireFormatAndValidation() {
        val msg = Hourly(
            30,
            day = 1,
            hours = listOf(WeatherHour(14, "Rain", temp = 20, pop = 40), WeatherHour(15, "Partly cloudy", temp = 19))
        )
        assertEquals(
            """{"t":"hourly","id":30,"day":1,"hours":[{"h":14,"cond":"Rain","temp":20,"pop":40},""" +
                """{"h":15,"cond":"Partly cloudy","temp":19}]}""",
            MessageCodec.encode(msg).decodeToString()
        )
        assertEquals(DecodeResult.Ok(msg), MessageCodec.decode(MessageCodec.encode(msg)))
        // A full day at the longest condition still fits one message.
        val full = Hourly(31, day = 6, hours = List(30) { WeatherHour(it % 24, "Lightning and heavy rain", -40, 100) })
        val n = Limits.normalize(full) as Hourly
        assertEquals(Limits.HOURS_MAX, n.hours.size)
        assertTrue(MessageCodec.encode(full).size < Limits.MESSAGE_MAX_BYTES / 2)
        for (bad in listOf(
            """{"t":"hourly","id":1,"day":7,"hours":[]}""",
            """{"t":"hourly","id":1,"day":0,"hours":[{"h":24,"cond":"x"}]}""",
            """{"t":"hourly","id":1,"day":0,"hours":[{"h":1,"cond":"x","pop":101}]}"""
        )) {
            val r = MessageCodec.decode(bad.encodeToByteArray())
            assertEquals(bad, Ack.ERR_BAD_FIELD, (r as DecodeResult.Error).err)
        }
    }

    @Test
    fun findPhoneWireFormat() {
        assertEquals("""{"t":"find","id":4,"on":true}""", MessageCodec.encode(FindPhone(4, true)).decodeToString())
        assertEquals(
            DecodeResult.Ok(FindPhone(5, false)),
            MessageCodec.decode("""{"t":"find","id":5,"on":false}""".encodeToByteArray())
        )
        val r = MessageCodec.decode("""{"t":"find","id":6}""".encodeToByteArray())
        assertEquals(Ack.ERR_BAD_FIELD, (r as DecodeResult.Error).err)
    }

    @Test
    fun mediaWireFormat() {
        val m = Media(
            7, active = true, app = "Music", title = "A song", artist = "Someone", playing = true,
            pos = 61_000, dur = 200_000, vol = 40, art = "a1b2"
        )
        assertEquals(
            """{"t":"media","id":7,"active":true,"access":true,"app":"Music","title":"A song",""" +
                """"artist":"Someone","playing":true,"pos":61000,"dur":200000,"vol":40,"muted":false,"art":"a1b2"}""",
            MessageCodec.encode(m).decodeToString()
        )
        assertEquals(DecodeResult.Ok(m), MessageCodec.decode(MessageCodec.encode(m)))
        assertEquals(
            """{"t":"media","id":1,"active":false,"access":false,"playing":false,"vol":0,"muted":false}""",
            MessageCodec.encode(Media(1, active = false, access = false)).decodeToString()
        )
        // Long text is cut so the message stays small.
        val long = MessageCodec.decode(MessageCodec.encode(m.copy(title = "x".repeat(200))))
        assertEquals(Limits.MEDIA_TITLE_MAX, ((long as DecodeResult.Ok).message as Media).title!!.length)
        val bad = MessageCodec.decode("""{"t":"media","id":2,"active":true,"vol":101}""".encodeToByteArray())
        assertEquals(Ack.ERR_BAD_FIELD, (bad as DecodeResult.Error).err)

        assertEquals(
            """{"t":"media_cmd","id":3,"op":"vol_up"}""",
            MessageCodec.encode(MediaCommand(3, MediaOp.VolumeUp)).decodeToString()
        )
        for (op in listOf("toggle", "next", "prev", "vol_up", "vol_down", "mute")) {
            val r = MessageCodec.decode("""{"t":"media_cmd","id":4,"op":"$op"}""".encodeToByteArray())
            assertTrue(op, r is DecodeResult.Ok)
        }
        val unknown = MessageCodec.decode("""{"t":"media_cmd","id":5,"op":"eject"}""".encodeToByteArray())
        assertEquals(Ack.ERR_BAD_FIELD, (unknown as DecodeResult.Error).err)
    }

    @Test
    fun stepsWireFormat() {
        val hours = List(24) { if (it in 8..9) 500 else 0 }
        val json = """{"t":"steps","id":3,"date":"2026-12-09","hours":[${hours.joinToString(",")}],"total":1000}"""
        assertEquals(
            DecodeResult.Ok(StepsDay(3, "2026-12-09", hours, 1000)),
            MessageCodec.decode(json.encodeToByteArray())
        )
        for (bad in listOf(
            json.replace("2026-12-09", "9 Dec"),
            json.replace("\"total\":1000", "\"total\":999"),
            json.replace("[0,", "[70000,").replace("\"total\":1000", "\"total\":71000"),
            """{"t":"steps","id":4,"date":"2026-12-09","hours":[1,2],"total":3}"""
        )) {
            assertEquals(
                bad,
                Ack.ERR_BAD_FIELD,
                (MessageCodec.decode(bad.encodeToByteArray()) as DecodeResult.Error).err
            )
        }
        assertEquals(
            """{"t":"settings","id":1,"wake_s":10,"lock_s":10,"step_goal":8000}""",
            MessageCodec.encode(WatchSettings(1, 10, 10, stepGoal = 8000)).decodeToString()
        )
        val low = MessageCodec.decode("""{"t":"settings","id":2,"wake_s":10,"step_goal":5}""".encodeToByteArray())
        assertEquals(Ack.ERR_BAD_FIELD, (low as DecodeResult.Error).err)
    }

    @Test
    fun queueWireFormat() {
        assertEquals(
            """{"t":"media_cmd","id":1,"op":"queue"}""",
            MessageCodec.encode(MediaCommand(1, MediaOp.Queue)).decodeToString()
        )
        assertEquals(
            """{"t":"media_cmd","id":2,"op":"play_item","qid":42}""",
            MessageCodec.encode(MediaCommand(2, MediaOp.PlayItem, qid = 42)).decodeToString()
        )
        val noQid = MessageCodec.decode("""{"t":"media_cmd","id":3,"op":"play_item"}""".encodeToByteArray())
        assertEquals(Ack.ERR_BAD_FIELD, (noQid as DecodeResult.Error).err)
        val q = Queue(4, listOf(QueueEntry(41, "Before", "A"), QueueEntry(42, "Now")), cur = 42)
        assertEquals(
            """{"t":"queue","id":4,"items":[{"qid":41,"title":"Before","artist":"A"},{"qid":42,"title":"Now"}],"cur":42}""",
            MessageCodec.encode(q).decodeToString()
        )
        assertEquals(DecodeResult.Ok(q), MessageCodec.decode(MessageCodec.encode(q)))
        // The longest queue, with the longest names, still fits one message.
        val big = Queue(5, List(30) { QueueEntry(1_000_000_000L + it, "t".repeat(99), "a".repeat(99)) }, 1)
        val bytes = MessageCodec.encode(big)
        assertTrue(bytes.size <= Limits.MESSAGE_MAX_BYTES)
        assertEquals(Queue.MAX_ITEMS, ((MessageCodec.decode(bytes) as DecodeResult.Ok).message as Queue).items.size)
    }

    @Test
    fun brightnessWireFormat() {
        assertEquals(
            """{"t":"brightness","id":1,"pct":60,"auto":true}""",
            MessageCodec.encode(Brightness(1, 60, auto = true)).decodeToString()
        )
        val manual = """{"t":"brightness","id":2,"pct":40,"auto":false}"""
        assertEquals(DecodeResult.Ok(Brightness(2, 40, auto = false)), MessageCodec.decode(manual.encodeToByteArray()))
        for (bad in listOf(0, 101)) {
            val msg = """{"t":"brightness","id":3,"pct":$bad,"auto":false}"""
            assertEquals(Ack.ERR_BAD_FIELD, (MessageCodec.decode(msg.encodeToByteArray()) as DecodeResult.Error).err)
        }
    }

    @Test
    fun playersWireFormat() {
        val p = Players(
            1,
            listOf(
                PlayerInfo(
                    "media_player.shield", "Living room", PlayerInfo.ST_PLAYING, app = "Netflix", title = "Chapter 1",
                    sub = "House of Cards S1 E1", pos = 61_000, dur = 3_600_000, vol = 40, art = "ab12"
                ),
                PlayerInfo("media_player.shield_2", "Bedroom", PlayerInfo.ST_OFF)
            )
        )
        assertEquals(
            """{"t":"players","id":1,"items":[{"eid":"media_player.shield","name":"Living room","st":"playing",""" +
                """"app":"Netflix","title":"Chapter 1","sub":"House of Cards S1 E1","pos":61000,"dur":3600000,""" +
                """"vol":40,"muted":false,"art":"ab12"},""" +
                """{"eid":"media_player.shield_2","name":"Bedroom","st":"off","muted":false}]}""",
            MessageCodec.encode(p).decodeToString()
        )
        assertEquals(DecodeResult.Ok(p), MessageCodec.decode(MessageCodec.encode(p)))
        // The most players, with the longest texts, still fit one message.
        val long = PlayerInfo(
            "media_player." + "x".repeat(50), "n".repeat(99), "standby", "a".repeat(99), "t".repeat(99),
            "s".repeat(99), Long.MAX_VALUE / 2, Long.MAX_VALUE / 2, 100, true, "k".repeat(99)
        )
        val bytes = MessageCodec.encode(Players(2, List(9) { long }))
        assertTrue(bytes.size <= Limits.MESSAGE_MAX_BYTES)
        assertEquals(
            Players.MAX_ITEMS,
            ((MessageCodec.decode(bytes) as DecodeResult.Ok).message as Players).items.size
        )
        val badVol = """{"t":"players","id":3,"items":[{"eid":"m.a","name":"A","st":"on","vol":101}]}"""
        assertEquals(Ack.ERR_BAD_FIELD, (MessageCodec.decode(badVol.encodeToByteArray()) as DecodeResult.Error).err)

        assertEquals(
            """{"t":"player_cmd","id":4,"eid":"media_player.shield","op":"power"}""",
            MessageCodec.encode(PlayerCommand(4, "media_player.shield", MediaOp.Power)).decodeToString()
        )
        val cmd = """{"t":"player_cmd","id":5,"eid":"media_player.shield","op":"vol_up"}"""
        assertEquals(
            DecodeResult.Ok(PlayerCommand(5, "media_player.shield", MediaOp.VolumeUp)),
            MessageCodec.decode(cmd.encodeToByteArray())
        )
        // Queue ops are for the phone's own player; power is for players only.
        val queue = """{"t":"player_cmd","id":6,"eid":"media_player.shield","op":"queue"}"""
        assertEquals(Ack.ERR_BAD_FIELD, (MessageCodec.decode(queue.encodeToByteArray()) as DecodeResult.Error).err)
        val power = """{"t":"media_cmd","id":7,"op":"power"}"""
        assertEquals(Ack.ERR_BAD_FIELD, (MessageCodec.decode(power.encodeToByteArray()) as DecodeResult.Error).err)
    }

    @Test
    fun cameraMessages() {
        assertEquals(
            """{"t":"cameras","id":1,"items":[{"eid":"camera.front_door","name":"Front door"}]}""",
            MessageCodec.encode(Cameras(1, listOf(CameraInfo("camera.front_door", "Front door")))).decodeToString()
        )
        assertEquals(
            """{"t":"snap","id":2,"eid":"camera.front_door","w":112,"h":63}""",
            MessageCodec.encode(SnapRequest(2, "camera.front_door", 112, 63)).decodeToString()
        )
        // A 20 kB picture: every part fits one message, and the parts put back together are the picture.
        val jpeg = ByteArray(20_000) { (it * 31).toByte() }
        val parts = CameraImage.split("camera.front_door", 240, 240, 1_765_200_000, jpeg)!!
        assertEquals(9, parts.size) // 26668 base64 characters
        val joined = StringBuilder()
        for ((i, p) in parts.withIndex()) {
            assertEquals(i, p.part)
            val bytes = MessageCodec.encode(p.copy(id = 60000 + i))
            assertTrue(bytes.size < Limits.MESSAGE_MAX_BYTES)
            assertEquals(DecodeResult.Ok(p.copy(id = 60000 + i)), MessageCodec.decode(bytes))
            joined.append(p.data)
        }
        assertTrue(jpeg.contentEquals(java.util.Base64.getDecoder().decode(joined.toString())))
        assertEquals(null, CameraImage.split("camera.x", 240, 240, null, ByteArray(60_000)))
        assertEquals(
            """{"t":"img","id":3,"eid":"camera.x","w":112,"h":63,"part":0,"parts":0,"data":"","err":"failed"}""",
            MessageCodec.encode(CameraImage.failed("camera.x", 112, 63, "failed").copy(id = 3)).decodeToString()
        )
        for (bad in listOf(
            """{"t":"snap","id":1,"eid":"camera.x","w":241,"h":63}""",
            """{"t":"img","id":1,"eid":"camera.x","w":112,"h":63,"part":2,"parts":2,"data":""}""",
            """{"t":"img","id":1,"eid":"camera.x","w":112,"h":63,"parts":0}"""
        )) {
            val r = MessageCodec.decode(bad.encodeToByteArray())
            assertEquals(bad, Ack.ERR_BAD_FIELD, (r as DecodeResult.Error).err)
        }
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
