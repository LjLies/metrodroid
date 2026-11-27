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
import au.id.micolous.metrodroid.time.Daystamp
import au.id.micolous.metrodroid.multi.FormattedString
import au.id.micolous.metrodroid.ui.HeaderListItem
import au.id.micolous.metrodroid.ui.ListItem
import au.id.micolous.metrodroid.ui.ListItemInterface
import au.id.micolous.metrodroid.util.ImmutableByteArray
import kotlinx.datetime.LocalDate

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
 *   17-23  product slot 2   } other; both slots can stay filled (not yet understood)
 *            bits 0-23     38 07 12: En1545-style network ID (380 = Italy)
 *            bits 56-67    date the product was loaded, in days since 2022-08-25
 *                          (checked against two top-ups 8 days apart)
 *            bits 128-143  same value on two tickets topped up at the same machine: sale
 *                          point / machine code?
 *   24-28  area A: tap-in (journey start) record
 *   29     flag A (0 or 1, meaning unknown)
 *   30-34  area B: tap-out record
 *   35     flag B (0 or 1, meaning unknown)
 *            bits 11-21    local time of day of the tap, in minutes (checked against 3 taps)
 *            bits 38-39    event type: 1 = tap-in, 2 = tap-out
 *          The date of the tap is not decoded yet.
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

private val PRODUCT_DATE_EPOCH = Daystamp(LocalDate(2022, 8, 25))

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

    /** For product slots: the day the product was loaded. */
    val loadedOn: Daystamp?
        get() = if (isEmpty) null else
            Daystamp(daysSinceEpoch = PRODUCT_DATE_EPOCH.daysSinceEpoch + data.getBitsFromBuffer(56, 12))

    /** For product slots: possibly the sale point / machine. */
    val salePointCode: Int? get() = if (isEmpty) null else data.getBitsFromBuffer(128, 16)

    /** For areas A/B: local time of day of the tap, in minutes since midnight. */
    val tapMinuteOfDay: Int? get() = if (isEmpty) null else data.getBitsFromBuffer(11, 11)

    /** For areas A/B: 1 = tap-in, 2 = tap-out. */
    val tapType: Int? get() = if (isEmpty) null else data.getBitsFromBuffer(38, 2)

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
        get() = "Experimental: decoded from very few samples. Tap dates are not decoded yet, " +
                "so the 90-minute window assumes the tap-in was today."

    val recordSlots: List<MilanUltralightRegion>
        get() = regions.filter { it.name.startsWith("Product") }

    val areas: List<MilanUltralightRegion>
        get() = regions.filter { it.name.startsWith("Area") }

    /** Time of the journey's tap-in (area A), in minutes since midnight; the date is unknown. */
    val tapInMinuteOfDay: Int?
        get() = areas.firstOrNull { it.tapType == 1 }?.tapMinuteOfDay

    override val info: List<ListItemInterface>
        get() {
            val items = mutableListOf<ListItemInterface>(HeaderListItem("Products"))
            val products = recordSlots.filter { !it.isEmpty }
            if (products.isEmpty())
                items += ListItem("Products", "none")
            for (slot in products) {
                items += ListItem(FormattedString("Loaded on (${slot.name.lowercase()})"), slot.loadedOn?.format())
                items += ListItem("Sale point code? (${slot.name.lowercase()})", slot.salePointCode?.toString(16))
            }

            items += HeaderListItem("Last journey")
            val taps = areas.filter { !it.isEmpty }
            if (taps.isEmpty())
                items += ListItem("Taps", "none")
            for (area in taps) {
                val label = when (area.tapType) {
                    1 -> "Tap-in (journey start)"
                    2 -> "Tap-out"
                    else -> "Tap, type ${area.tapType}"
                }
                items += ListItem(label, hhmm(area.tapMinuteOfDay ?: 0) + " (date not decoded)")
            }
            tapInMinuteOfDay?.let {
                items += ListItem("$JOURNEY_MINUTES-minute window ends", hhmm(it + JOURNEY_MINUTES) +
                        " (if the tap-in was today)")
            }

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
