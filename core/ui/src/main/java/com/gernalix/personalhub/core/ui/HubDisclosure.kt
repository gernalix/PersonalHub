package com.gernalix.personalhub.core.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable

@Composable
fun HubDisclosure(expanded: Boolean, label: String, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = label)
    }
}

enum class HubFieldRole {
    Account, Card, Category, Person, Place, Company, Country, Product, Delivery, Status,
    Order, Timer, Prescription, Event, Conversation, Application, Type, Chain, Currency,
    Street, Building, Neighbourhood, City, Nationality, Age, Custom,
    Macro, Dose, AsNeeded, Rating, Enjoyment, Practice, Group,
    Video, Audio, Sender, Channel, Module, Operation, Record,
    Counter, Date, Clock, Resource, Mail, Phone, Travel, Reminder, Source, Activity, Measure, Schedule, Changed,
}

/** Metadata wraps only between complete cells, in the same rhythm across modules. */
@Composable
fun HubFieldFlow(modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically,
        content = content)
}

/** A symbol and the value it describes always occupy the same flow cell. */
@Composable
fun HubFieldGroup(role: HubFieldRole?, description: String?, content: @Composable () -> Unit) {
    if (role == null) {
        content()
        return
    }
    val icon = when (role) {
        HubFieldRole.Account -> Icons.Outlined.AccountBalance
        HubFieldRole.Card -> Icons.Outlined.CreditCard
        HubFieldRole.Category -> Icons.Outlined.Category
        HubFieldRole.Person -> Icons.Outlined.Person
        HubFieldRole.Place -> Icons.Outlined.LocationOn
        HubFieldRole.Company -> Icons.Outlined.Business
        HubFieldRole.Country -> Icons.Outlined.Public
        HubFieldRole.Product -> Icons.Outlined.ShoppingBag
        HubFieldRole.Delivery -> Icons.Outlined.LocalShipping
        HubFieldRole.Status -> Icons.Outlined.Info
        HubFieldRole.Order -> Icons.Outlined.ReceiptLong
        HubFieldRole.Timer -> Icons.Outlined.Timer
        HubFieldRole.Prescription -> Icons.Outlined.Medication
        HubFieldRole.Event -> Icons.Outlined.Event
        HubFieldRole.Conversation -> Icons.Outlined.Forum
        HubFieldRole.Application -> Icons.Outlined.Apps
        HubFieldRole.Type -> Icons.Outlined.Category
        HubFieldRole.Chain -> Icons.Outlined.Storefront
        HubFieldRole.Currency -> Icons.Outlined.Payments
        HubFieldRole.Street -> Icons.Outlined.Signpost
        HubFieldRole.Building -> Icons.Outlined.Apartment
        HubFieldRole.Neighbourhood -> Icons.Outlined.Map
        HubFieldRole.City -> Icons.Outlined.LocationCity
        HubFieldRole.Nationality -> Icons.Outlined.Flag
        HubFieldRole.Age -> Icons.Outlined.Cake
        HubFieldRole.Custom -> Icons.Outlined.ShortText
        HubFieldRole.Macro -> Icons.Outlined.ViewModule
        HubFieldRole.Dose -> Icons.Outlined.Science
        HubFieldRole.AsNeeded -> Icons.Outlined.Schedule
        HubFieldRole.Rating -> Icons.Outlined.StarOutline
        HubFieldRole.Enjoyment -> Icons.Outlined.FavoriteBorder
        HubFieldRole.Practice -> Icons.Outlined.FavoriteBorder
        HubFieldRole.Group -> Icons.Outlined.Groups
        HubFieldRole.Video -> Icons.Outlined.Videocam
        HubFieldRole.Audio -> Icons.Outlined.Mic
        HubFieldRole.Sender -> Icons.Outlined.PersonOutline
        HubFieldRole.Channel -> Icons.Outlined.Campaign
        HubFieldRole.Module -> Icons.Outlined.Widgets
        HubFieldRole.Operation -> Icons.Outlined.History
        HubFieldRole.Record -> Icons.Outlined.Article
        HubFieldRole.Counter -> Icons.Outlined.HourglassEmpty
        HubFieldRole.Date -> Icons.Outlined.CalendarToday
        HubFieldRole.Clock -> Icons.Outlined.Schedule
        HubFieldRole.Resource -> Icons.Outlined.Link
        HubFieldRole.Mail -> Icons.Outlined.MailOutline
        HubFieldRole.Phone -> Icons.Outlined.Phone
        HubFieldRole.Travel -> Icons.Outlined.Directions
        HubFieldRole.Reminder -> Icons.Outlined.NotificationsNone
        HubFieldRole.Source -> Icons.Outlined.Input
        HubFieldRole.Activity -> Icons.Outlined.DirectionsRun
        HubFieldRole.Measure -> Icons.Outlined.Straighten
        HubFieldRole.Schedule -> Icons.Outlined.DateRange
        HubFieldRole.Changed -> Icons.Outlined.Difference
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, description, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}
