package com.gernalix.personalhub.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private enum class SectionStyle(val icon: ImageVector, val light: Color, val dark: Color) {
    People(Icons.Outlined.People, Color(0xFF704294), Color(0xFFDAB5FA)),
    Places(Icons.Outlined.LocationOn, Color(0xFF00676E), Color(0xFF86DBE0)),
    Timer(Icons.Outlined.Timer, Color(0xFF2858A6), Color(0xFFAAC9FF)),
    SinceWhen(Icons.Outlined.Schedule, Color(0xFF454D96), Color(0xFFBDC2FF)),
    Countdown(Icons.Outlined.HourglassEmpty, Color(0xFF855016), Color(0xFFFFCF93)),
    Alerts(Icons.Outlined.Alarm, Color(0xFF933630), Color(0xFFFFB4AB)),
    Substances(Icons.Outlined.Medication, Color(0xFF47651C), Color(0xFFB8DB84)),
    Sex(Icons.Outlined.FavoriteBorder, Color(0xFF9C3559), Color(0xFFFFB0CE)),
    Shipments(Icons.Outlined.LocalShipping, Color(0xFF9A4A0C), Color(0xFFFFB77A)),
    Notifications(Icons.Outlined.NotificationsNone, Color(0xFF754E05), Color(0xFFFFD177)),
    Finance(Icons.Outlined.AccountBalanceWallet, Color(0xFF166B4A), Color(0xFF8FDEB5)),
    Transactions(Icons.Outlined.ReceiptLong, Finance.light, Finance.dark),
    Products(Icons.Outlined.ShoppingBag, Finance.light, Finance.dark),
    Bank(Icons.Outlined.AccountBalance, Finance.light, Finance.dark),
    History(Icons.Outlined.History, Color(0xFF415B70), Color(0xFFB1D0E8)),
    Other(Icons.Outlined.Link, Color(0xFF51585D), Color(0xFFD6DDE2)),
}

private fun sectionStyle(module: String) = when (module) {
    "people" -> SectionStyle.People
    "places" -> SectionStyle.Places
    "timer" -> SectionStyle.Timer
    "since_when" -> SectionStyle.SinceWhen
    "countdown" -> SectionStyle.Countdown
    "alerts" -> SectionStyle.Alerts
    "substances" -> SectionStyle.Substances
    "sesso" -> SectionStyle.Sex
    "shipments" -> SectionStyle.Shipments
    "notifications" -> SectionStyle.Notifications
    "soldi" -> SectionStyle.Finance
    "soldi.transactions" -> SectionStyle.Transactions
    "soldi.products" -> SectionStyle.Products
    "soldi.bank" -> SectionStyle.Bank
    "history" -> SectionStyle.History
    else -> SectionStyle.Other
}

/** Draw the outline in adjoining pieces, so the list can still compose each row lazily. */
@Composable
private fun ResultCardPiece(
    module: String, header: Boolean, last: Boolean, content: @Composable (Color, Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val night = scheme.surface.luminance() < .5f
    val style = sectionStyle(module)
    val ink = if (night) style.dark else style.light
    val fill = if (header) lerp(scheme.surface, ink, if (night) .19f else .135f) else scheme.surfaceContainerLowest
    val line = lerp(scheme.surface, ink, .33f)
    fun corners(size: Int): RoundedCornerShape {
        val top = if (header) size.dp else 0.dp
        val bottom = if (last) size.dp else 0.dp
        return RoundedCornerShape(top, top, bottom, bottom)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().background(line, corners(16))
            .padding(start = 1.dp, end = 1.dp, top = if (header) 1.dp else 0.dp, bottom = if (last) 1.dp else 0.dp),
        shape = corners(15), color = fill,
    ) { content(ink, night) }
}

@Composable
fun HubResultCardHeader(
    module: String, title: String, count: String, summary: String, expanded: Boolean,
    stateLabel: String, actionLabel: String, onToggle: () -> Unit,
) {
    // An opaque gap prevents rows showing through the corners of a pinned header.
    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(top = 16.dp)) {
        ResultCardPiece(module, header = true, last = !expanded) { ink, night ->
            val largeText = LocalDensity.current.fontScale >= 1.3f
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp)
                    .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = onToggle)
                    .semantics {
                        heading()
                        text = AnnotatedString(summary)
                        stateDescription = stateLabel
                    }.padding(horizontal = if (largeText) 10.dp else 14.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(if (largeText) 6.dp else 10.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(sectionStyle(module).icon, null, Modifier.size(23.dp), tint = ink)
                // Let the whole counter move below a long title before splitting the title to fit it.
                FlowRow(
                    Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically, verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(title, Modifier.padding(end = 6.dp).clearAndSetSemantics {}, color = ink,
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Surface(shape = CircleShape, color = ink, contentColor = if (night) Color(0xFF101719) else Color.White) {
                        Box(Modifier.defaultMinSize(minWidth = 26.dp, minHeight = 26.dp)
                            .padding(horizontal = 7.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
                            Text(count, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                    Modifier.size(22.dp), tint = ink)
            }
        }
    }
}

@Composable
fun HubResultCardRow(module: String, last: Boolean, divider: Boolean = true, content: @Composable () -> Unit) {
    ResultCardPiece(module, header = false, last = last) { _, _ ->
        Column {
            content()
            if (divider && !last) HorizontalDivider(Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
        }
    }
}
