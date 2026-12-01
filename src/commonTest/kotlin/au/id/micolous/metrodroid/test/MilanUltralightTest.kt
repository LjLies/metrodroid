/*
 * MilanUltralightTest.kt
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package au.id.micolous.metrodroid.test

import au.id.micolous.metrodroid.serializers.JsonKotlinFormat
import au.id.micolous.metrodroid.transit.milan.MilanUltralightTransitData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MilanUltralightTest : BaseInstrumentedTest() {
    private fun load(name: String): MilanUltralightTransitData {
        val card = JsonKotlinFormat.readCard(loadAsset("milan/$name.json"))
        val parsed = card.parseTransitData()
        assertNotNull(parsed, "milan/$name.json was not recognised")
        assertTrue(parsed is MilanUltralightTransitData,
                "milan/$name.json parsed as ${parsed::class.simpleName}")
        assertEquals("Milano STIBM (Ultralight)", card.parseTransitIdentity()?.name)
        return parsed
    }

    private fun MilanUltralightTransitData.emptiness() = regions.map { it.isEmpty }

    @Test
    fun testLoadedA() {
        val d = load("mi1mi3_loaded_a")
        // slot 1, slot 2, area A, area B
        assertEquals(listOf(false, false, true, false), d.emptiness())
        assertEquals(listOf(1, 0), d.regions.mapNotNull { it.flag })
    }

    @Test
    fun testLoadedB() {
        val d = load("mi1mi3_loaded_b")
        assertEquals(listOf(false, false, true, false), d.emptiness())
        assertEquals(listOf(0, 1), d.regions.mapNotNull { it.flag })
    }

    @Test
    fun testEmpty() {
        val d = load("empty")
        assertEquals(listOf(true, false, false, true), d.emptiness())
        assertEquals(listOf(1, 1), d.regions.mapNotNull { it.flag })
    }

    @Test
    fun testTopUp() {
        // Same ticket as "empty", read with UL Dumper just before and after a top-up at a machine.
        // The extra "ulDumper" JSON object must not stop Metrodroid from importing the file.
        val before = load("used_before_topup")
        assertEquals(listOf(true, false, false, true), before.emptiness())
        assertEquals(listOf(1, 1), before.regions.mapNotNull { it.flag })
        // The new product goes into the other record slot; the old slot, both areas and both
        // flags are cleared.
        val after = load("used_after_topup")
        assertEquals(listOf(false, true, true, true), after.emptiness())
        assertEquals(listOf(0, 0), after.regions.mapNotNull { it.flag })
    }

    private fun MilanUltralightTransitData.salePoints() =
            recordSlots.mapNotNull { it.salePointCode?.toString(16) }

    /** Non-empty tap records as "type@tap-time/journey-start", in area order (A, B). */
    private fun MilanUltralightTransitData.taps() =
            areas.filter { !it.isEmpty }.map { "${it.tapType}@${it.tapMinuteOfDay}/${it.journeyStartMinuteOfDay}" }

    private fun hm(h: Int, m: Int) = h * 60 + m

    @Test
    fun testSalePoints() {
        assertEquals(listOf("3956"), load("used_after_topup").salePoints())  // Tre Torri
        assertEquals(listOf("3926"), load("a_after_topup").salePoints())     // Garibaldi M5
        assertEquals(listOf("3946"), load("a_after_topup_mid_journey").salePoints())  // Domodossola M5
    }

    @Test
    fun testTaps() {
        assertEquals(listOf(), load("a_after_topup").taps())
        // Journey 1: tap-in at Domodossola M5 16:29 (written to area B), tap-out at Centrale 16:45
        // (area A). Every record carries the journey start time.
        assertEquals(listOf("1@${hm(16, 29)}/${hm(16, 29)}"),
                load("a_trip1_after_tapin").taps())
        assertEquals(listOf("2@${hm(16, 45)}/${hm(16, 29)}", "1@${hm(16, 29)}/${hm(16, 29)}"),
                load("a_trip1_after_tapout").taps())
        // Journey 2: tap-in at Garibaldi M5 18:46, tap-out at Domodossola M5 18:58.
        assertEquals(listOf("1@${hm(18, 46)}/${hm(18, 46)}"), load("a_after_tapin").taps())
        assertEquals(listOf("1@${hm(18, 46)}/${hm(18, 46)}", "2@${hm(18, 58)}/${hm(18, 46)}"),
                load("a_after_tapout").taps())
        assertEquals(hm(18, 46), load("a_after_tapout").journeyStartMinuteOfDay)
        // A top-up during the journey keeps the last tap record, so the window is still known.
        assertEquals(hm(18, 46), load("a_after_topup_mid_journey").journeyStartMinuteOfDay)
        // The used ticket's train on 18 Nov, around 13:40.
        assertEquals(listOf("1@${hm(13, 43)}/${hm(13, 43)}"), load("empty").taps())
    }

    @Test
    fun testStationCode() {
        // Domodossola M5 gives the same station number for a tap-in and an exit on different
        // journeys; it is ATM's number, as on the RicaricaMi card (e.g. Garibaldi M5 0x3b9).
        val domoIn = load("a_trip1_after_tapin").areas.first { it.tapType == 1 }.stationCode
        val domoOut = load("a_after_tapout").areas.first { it.tapType == 2 }.stationCode
        assertEquals(domoIn, domoOut)
        assertEquals(0x3bd, domoIn)
        assertEquals(0x3b9, load("a_after_tapin").areas.first { it.tapType == 1 }.stationCode)
        assertEquals(0x39f, load("a_trip1_after_tapout").areas.first { it.tapType == 2 }.stationCode)
    }

    @Test
    fun testSerialMatchesPrintedNumber() {
        // Printed on the (real) ticket as "01-54542119393739012".
        assertEquals("54542119393739012", load("empty").serialNumber)
    }

    @Test
    fun testSharedRecord() {
        // Two different tickets carry a byte-identical record: records are not keyed per card.
        val a = load("mi1mi3_loaded_a").regions[1].data
        val b = load("mi1mi3_loaded_b").regions[0].data
        assertEquals(a, b)
    }
}
