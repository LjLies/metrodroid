/*
 * MilanUltralightTransitData.kt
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

package au.id.micolous.metrodroid.transit.milan

import au.id.micolous.metrodroid.card.ultralight.UltralightCard
import au.id.micolous.metrodroid.card.ultralight.UltralightCardTransitFactory
import au.id.micolous.metrodroid.multi.Parcelable
import au.id.micolous.metrodroid.multi.Parcelize
import au.id.micolous.metrodroid.transit.TransitData
import au.id.micolous.metrodroid.transit.TransitIdentity
import au.id.micolous.metrodroid.ui.HeaderListItem
import au.id.micolous.metrodroid.ui.ListItem
import au.id.micolous.metrodroid.ui.ListItemInterface
import au.id.micolous.metrodroid.util.ImmutableByteArray
import au.id.micolous.metrodroid.util.StationTableReader

/*
 * Milan (STIBM: ATM, Trenord, ...) disposable / reloadable paper tickets on MIFARE Ultralight EV1
 * (MF0UL21).
 *
 * EXPERIMENTAL. Partly decoded from a handful of before/after dumps (purchase, tap-in, tap-out).
 *
 * Layout observed so far (page numbers in decimal, bit offsets MSB-first within a record):
 *
 *   0-1    UID; printed on the ticket as "01-" + UID bytes reversed, in decimal
 *   4      86 08 00 00   constant on every sample: used for detection
 *   5      00 00 00 00
 *   6-9    authentication codes, one 32-bit word per region below (6: area A, 7: area B,
 *          8: product slot 1, 9: product slot 2); rewritten whenever that region changes
 *   10-16  product slot 1   } a top-up writes the new product into one slot and clears the
 *   17-23  product slot 2   } other, unless a journey is still running
 *            bits 0-23     38 07 12: En1545-style network ID (380 = Italy)
 *            bits 56-67    grows over time (not a day count: two top-ups on the same day
 *                          differ by one)
 *            bits 128-143  sale point: 12-bit station + 4-bit machine. Stations seen:
 *                          0x392 Garibaldi M5, 0x394 Domodossola M5, 0x395 Tre Torri
 *                          (machines 0 and 6). Not the stop IDs of ATM's GTFS feed.
 *   24-28  area A   } tap records; the reader picks the area, so either can hold a tap-in
 *   30-34  area B   } or a tap-out. Current records use the first 3 pages:
 *            bits 0-10     constant within a journey; +1 when a top-up copies the record
 *            bits 11-21    local time of day of this tap, in minutes
 *            bits 38-39    1 = the journey's first tap-in, 2 = any later validation (exit,
 *                          or re-entry within the journey)
 *            bit 37        set on a re-entry within the journey
 *            bits 57-67    station: ATM's 11-bit station number, the same one the RicaricaMi
 *                          card uses (numbers run consecutively along each line)
 *            bits 72-82    local time of day of the journey's first tap-in, in minutes;
 *                          copied into every record of the journey
 *            page 4        0x20000000 from a re-entry onwards
 *          Checked against 16 taps on 6 journeys over 3 days. No tap date was found in any
 *          readable field: it may exist only inside the authentication code.
 *          An older 5-page record format (seen once, as a tap-out) is not decoded.
 *   29, 35 flags for areas A and B (0 or 1, meaning unknown)
 *
 * Not readable through Metrodroid's dump format, but useful: one-way counter 0 is
 * (number of top-ups << 16) + (0xffff - products not yet used); counter 2 grows with every
 * transaction.
 */

private const val NAME = "Milano STIBM (Ultralight)"

private const val HEADER_PAGE = 4
private const val HEADER_MAGIC = 0x86080000.toInt()

/** Validity of a Mi1-Mi3 ticket from the first tap-in. */
private const val JOURNEY_MINUTES = 90

/** Sale point stations seen so far (top 12 bits of page 14 of a product record). */
private val SALE_POINT_STATIONS = mapOf(
        0x392 to "Garibaldi M5",
        0x394 to "Domodossola M5",
        0x395 to "Tre Torri",
        0x3b5 to "Centrale M2",
        0x5e0 to "Domodossola FN"
)

/**
 * ATM station numbers. They run consecutively along each line: M5 is 0x3b0 + position from
 * Bignami (checked on 7 stations), M2 is 0x35c + position from Cascina Gobba as far as
 * Garibaldi (checked on 3), then one number is skipped before Porta Genova (0x36c). Other
 * numbers are looked up in the RicaricaMi station database, which uses the same numbering
 * (metro = transport type 1, Trenord = 7 or 9).
 */
private val TAP_STATIONS = mapOf(
        0x3b1 to "Bignami M5",
        0x3b2 to "Ponale M5",
        0x3b3 to "Bicocca M5",
        0x3b4 to "Ca' Granda M5",
        0x3b5 to "Istria M5",
        0x3b6 to "Marche M5",
        0x3b7 to "Zara M5",
        0x3b8 to "Isola M5",
        0x3b9 to "Garibaldi FS M5",
        0x3ba to "Monumentale M5",
        0x3bb to "Cenisio M5",
        0x3bc to "Gerusalemme M5",
        0x3bd to "Domodossola M5",
        0x3be to "Tre Torri M5",
        0x3bf to "Portello M5",
        0x3c0 to "Lotto M5",
        0x3c1 to "Segesta M5",
        0x3c2 to "San Siro Ippodromo M5",
        0x3c3 to "San Siro Stadio M5",
        0x35d to "Cascina Gobba M2",
        0x35e to "Crescenzago M2",
        0x35f to "Cimiano M2",
        0x360 to "Udine M2",
        0x361 to "Lambrate FS M2",
        0x362 to "Piola M2",
        0x363 to "Loreto M2",
        0x364 to "Caiazzo M2",
        0x365 to "Centrale FS M2",
        0x366 to "Gioia M2",
        0x367 to "Garibaldi FS M2",
        0x36c to "Porta Genova M2",
        0x39f to "Centrale FS (shared M2/M3 gates)",
        0x57d to "Domodossola FN"
)

private fun stationName(code: Int): String {
    TAP_STATIONS[code]?.let { return it }
    for (transport in listOf(1, 7, 9)) {
        val station = StationTableReader.getStationNoFallback("ricaricami", code or (transport shl 24),
                code.toString(16))
        station?.stationName?.unformatted?.let { return it }
    }
    return "station ${code.toString(16)}"
}

private fun salePointName(code: Int): String {
    val station = SALE_POINT_STATIONS[code shr 4] ?: "station ${(code shr 4).toString(16)}"
    return "$station? (machine ${code and 0xf})"
}

private fun hhmm(minutes: Int): String {
    val m = ((minutes % 1440) + 1440) % 1440
    return (m / 60).toString().padStart(2, '0') + ":" + (m % 60).toString().padStart(2, '0')
}

@Parcelize
data class MilanUltralightRegion(
        val name: String,
        val firstPage: Int,
        val data: ImmutableByteArray,
        val flag: Int?
) : Parcelable {
    val isEmpty: Boolean get() = data.isAllZero()

    val lastPage: Int get() = firstPage + data.size / 4 - 1

    /** Page-by-page hex, so values can be compared directly with the raw dump. */
    val pagesHex: String
        get() = (0 until data.size / 4).joinToString(" ") { data.sliceOffLen(it * 4, 4).toHexString() }

    /** For product slots: the sale point / machine. */
    val salePointCode: Int? get() = if (isEmpty) null else data.getBitsFromBuffer(128, 16)

    /** For areas A/B: true for the current 3-page tap record format (page 4 may hold 0x20). */
    val isTapRecord: Boolean get() = !isEmpty && data.sliceOffLen(13, 7).isAllZero() &&
            (data[12].toInt() and 0x0f) == 0

    /** For areas A/B: local time of day of the tap, in minutes since midnight. */
    val tapMinuteOfDay: Int? get() = if (isEmpty) null else data.getBitsFromBuffer(11, 11)

    /** For areas A/B: 1 = the journey's first tap-in, 2 = a later validation. */
    val tapType: Int? get() = if (isTapRecord) data.getBitsFromBuffer(38, 2) else null

    /** For areas A/B: time of day of the journey's first tap-in, in minutes since midnight. */
    val journeyStartMinuteOfDay: Int? get() = if (isTapRecord) data.getBitsFromBuffer(72, 11) else null

    /** For areas A/B: ATM's station number (11 bits, as on the RicaricaMi card). */
    val stationCode: Int? get() = if (isTapRecord) data.getBitsFromBuffer(57, 11) else null

    fun listItems(): List<ListItemInterface> {
        val title = "$name (pages $firstPage–$lastPage)"
        val items = mutableListOf<ListItemInterface>(
                ListItem(title, if (isEmpty) "empty" else pagesHex))
        if (flag != null)
            items += ListItem("$name flag", flag.toString())
        return items
    }
}

@Parcelize
data class MilanUltralightTransitData(
        val authenticator: ImmutableByteArray,
        val regions: List<MilanUltralightRegion>,
        private val serial: Long
) : TransitData() {
    /** Matches the number printed on the ticket (after its "01-" prefix). */
    override val serialNumber: String get() = serial.toString()

    override val cardName get() = NAME

    override val warning: String
        get() = "Experimental: decoded from very few samples. The date of a journey is not " +
                "decoded yet, so the 90-minute window assumes it started today."

    val recordSlots: List<MilanUltralightRegion>
        get() = regions.filter { it.name.startsWith("Product") }

    val areas: List<MilanUltralightRegion>
        get() = regions.filter { it.name.startsWith("Area") }

    /** The most recent tap record (latest time of day; taps after midnight are not handled). */
    val lastTap: MilanUltralightRegion?
        get() = areas.filter { it.isTapRecord }.maxByOrNull { it.tapMinuteOfDay ?: -1 }

    /** Time of the last journey's first tap-in, in minutes since midnight; the date is unknown. */
    val journeyStartMinuteOfDay: Int? get() = lastTap?.journeyStartMinuteOfDay

    override val info: List<ListItemInterface>
        get() {
            val items = mutableListOf<ListItemInterface>(HeaderListItem("Last journey"))
            val start = journeyStartMinuteOfDay
            if (start == null) {
                items += ListItem("Journey", "none recorded")
            } else {
                items += ListItem("Started (first tap-in)", hhmm(start))
                items += ListItem("$JOURNEY_MINUTES-minute window ends", hhmm(start + JOURNEY_MINUTES) +
                        " (if it started today)")
            }
            for (area in areas.filter { !it.isEmpty }.sortedBy { it.tapMinuteOfDay }) {
                val label = when (area.tapType) {
                    1 -> "First tap-in"
                    2 -> "Later validation (exit or re-entry)"
                    null -> "Tap (older record format)"
                    else -> "Tap, type ${area.tapType}"
                }
                val station = area.stationCode?.let { ", " + stationName(it) } ?: ""
                items += ListItem(label, hhmm(area.tapMinuteOfDay ?: 0) + station)
            }

            items += HeaderListItem("Products")
            val products = recordSlots.filter { !it.isEmpty }
            if (products.isEmpty())
                items += ListItem("Products", "none")
            for (slot in products)
                items += ListItem("Sale point (${slot.name.lowercase()})",
                        slot.salePointCode?.let { salePointName(it) })

            items += HeaderListItem("Raw data")
            items += recordSlots.flatMap { it.listItems() }
            items += areas.flatMap { it.listItems() }
            items += ListItem("Authentication codes (pages 6\u20139)", authenticator.toHexString())
            return items
        }

    companion object {
        internal fun parse(card: UltralightCard): MilanUltralightTransitData {
            fun flag(page: Int) = card.getPage(page).data.byteArrayToInt()
            return MilanUltralightTransitData(
                    serial = getSerial(card),
                    authenticator = card.readPages(6, 4),
                    regions = listOf(
                            MilanUltralightRegion("Product slot 1", 10, card.readPages(10, 7), null),
                            MilanUltralightRegion("Product slot 2", 17, card.readPages(17, 7), null),
                            MilanUltralightRegion("Area A", 24, card.readPages(24, 5), flag(29)),
                            MilanUltralightRegion("Area B", 30, card.readPages(30, 5), flag(35))
                    )
            )
        }
    }
}

/** The 7-byte UID in reverse byte order, as decimal: this is what is printed on the ticket. */
private fun getSerial(card: UltralightCard) =
        (card.getPage(0).data.sliceOffLen(0, 3) + card.getPage(1).data).byteArrayToLongReversed()

object MilanUltralightTransitFactory : UltralightCardTransitFactory {
    override fun check(card: UltralightCard): Boolean {
        if (card.pages.size < 36)
            return false
        return card.getPage(HEADER_PAGE).data.byteArrayToInt() == HEADER_MAGIC &&
                card.getPage(HEADER_PAGE + 1).data.isAllZero()
    }

    override fun parseTransitData(card: UltralightCard) = MilanUltralightTransitData.parse(card)

    override fun parseTransitIdentity(card: UltralightCard) = TransitIdentity(NAME, getSerial(card).toString())
}
