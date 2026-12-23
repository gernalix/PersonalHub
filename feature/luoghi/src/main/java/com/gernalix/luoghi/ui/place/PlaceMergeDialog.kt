package com.gernalix.luoghi.ui.place

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gernalix.luoghi.R
import com.gernalix.luoghi.capsules.places.PlaceSearch
import com.gernalix.luoghi.data.PlaceEntity
import com.gernalix.luoghi.data.PlaceIdentity
import com.gernalix.luoghi.data.PlaceMergeService
import com.gernalix.personalhub.core.ui.HubInputAlertDialog
import com.gernalix.personalhub.core.ui.HubSearchField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class MergePage { REVIEW, BATCH, PICK_TARGET, PICK_SOURCE, CONFIRM }

@Composable
internal fun PlaceMergeDialog(places: List<PlaceEntity>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(MergePage.REVIEW) }
    var target by remember { mutableStateOf<PlaceEntity?>(null) }
    var source by remember { mutableStateOf<PlaceEntity?>(null) }
    var query by remember { mutableStateOf("") }
    var pairs by remember { mutableStateOf<List<PlaceIdentity.Pairing>?>(null) }
    var reviewed by remember { mutableStateOf<List<PlaceIdentity.Pairing>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<PlaceMergeService.Result?>(null) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(refresh) {
        try {
            pairs = PlaceMergeService.preview(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val safe = remember(pairs) { PlaceIdentity.safePairs(pairs.orEmpty()) }
    val candidates = pairs.orEmpty()
    fun pick(a: PlaceEntity, b: PlaceEntity) {
        target = a
        source = b
        page = MergePage.CONFIRM
    }
    fun submit(batch: Boolean) {
        if (busy) return
        val a = target
        val b = source
        if (!batch && (a == null || b == null)) return
        busy = true
        failed = false
        scope.launch {
            try {
                result = if (batch) PlaceMergeService.mergeSafe(context, reviewed)
                    else PlaceMergeService.merge(context, requireNotNull(a), requireNotNull(b))
                page = MergePage.REVIEW
                target = null
                source = null
                reviewed = emptyList()
                pairs = null
                refresh++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                page = MergePage.REVIEW
                pairs = null
                refresh++
            } finally {
                busy = false
            }
        }
    }
    HubInputAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.place_merge_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (failed) Text(stringResource(R.string.place_merge_error), color = MaterialTheme.colorScheme.error)
                result?.let { value ->
                    Text(stringResource(R.string.place_merge_result, value.merged, value.blocked))
                    if (value.blocked > 0) Text(stringResource(when (value.conflict) {
                        "changed" -> R.string.place_merge_changed
                        "duplicate_visit" -> R.string.place_merge_duplicate_visit
                        else -> R.string.place_merge_conflict
                    }), color = MaterialTheme.colorScheme.error)
                    if (value.geofencePending) Text(stringResource(R.string.place_merge_geofence_pending))
                }
                when (page) {
                    MergePage.REVIEW -> {
                        Text(stringResource(R.string.place_merge_explanation))
                        if (pairs == null && !failed) Text(stringResource(R.string.place_merge_loading))
                        if (pairs != null && candidates.isEmpty()) Text(stringResource(R.string.place_merge_empty))
                        if (safe.isNotEmpty()) OutlinedButton(
                            onClick = { reviewed = safe; page = MergePage.BATCH },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.place_merge_safe, safe.size)) }
                        OutlinedButton(onClick = {
                            query = ""; target = null; source = null; page = MergePage.PICK_TARGET
                        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.place_merge_manual))
                        }
                        if (candidates.isNotEmpty()) {
                            Text(stringResource(R.string.place_merge_review, candidates.size))
                            LazyColumn(Modifier.heightIn(max = 300.dp)) {
                                items(candidates, key = { it.target.uuid + ":" + it.source.uuid }) { pair ->
                                    Column(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                        pick(pair.target, pair.source)
                                    }.padding(vertical = 8.dp)) {
                                        MergePlaceLabel(pair.target, true)
                                        MergePlaceLabel(pair.source, false)
                                        Text(stringResource(R.string.place_merge_distance, pair.distance.roundToInt()),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                    MergePage.BATCH -> {
                        Text(stringResource(R.string.place_merge_explanation))
                        LazyColumn(Modifier.heightIn(max = 350.dp)) {
                            items(reviewed) { pair ->
                                Column(Modifier.padding(vertical = 8.dp)) {
                                    MergePlaceLabel(pair.target, true)
                                    MergePlaceLabel(pair.source, false)
                                    Text(stringResource(R.string.place_merge_distance, pair.distance.roundToInt()))
                                }
                            }
                        }
                    }
                    MergePage.PICK_TARGET, MergePage.PICK_SOURCE -> {
                        Text(stringResource(if (page == MergePage.PICK_TARGET)
                            R.string.place_merge_pick_target else R.string.place_merge_pick_source))
                        HubSearchField(query, { query = it }, label = stringResource(R.string.place_merge_search))
                        val matching = places.filter { !it.archived && (page == MergePage.PICK_TARGET || it.uuid != target?.uuid) &&
                            PlaceSearch.matches(it, emptyList(), query) }.sortedBy { it.nickname.lowercase() }
                        LazyColumn(Modifier.heightIn(max = 350.dp)) {
                            items(matching, key = { it.uuid }) { place ->
                                Column(Modifier.fillMaxWidth().clickable {
                                    if (page == MergePage.PICK_TARGET) {
                                        target = place; query = ""; page = MergePage.PICK_SOURCE
                                    } else {
                                        source = place; page = MergePage.CONFIRM
                                    }
                                }.padding(vertical = 8.dp)) {
                                    Text(place.nickname, style = MaterialTheme.typography.titleSmall)
                                    Text(place.address ?: stringResource(R.string.place_merge_no_address),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    MergePage.CONFIRM -> {
                        Text(stringResource(R.string.place_merge_explanation))
                        target?.let { MergePlaceLabel(it, true) }
                        source?.let { MergePlaceLabel(it, false) }
                        val distance = source?.let { PlaceIdentity.distanceMeters(target?.lat, target?.lon, it) }
                        distance?.let { Text(stringResource(R.string.place_merge_distance, it.roundToInt())) }
                        OutlinedButton(onClick = {
                            val previous = target; target = source; source = previous
                        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.place_merge_swap))
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (page) {
                MergePage.CONFIRM -> TextButton(onClick = { submit(false) }, enabled = !busy && target != null && source != null) {
                    Text(stringResource(R.string.place_merge_confirm))
                }
                MergePage.BATCH -> TextButton(onClick = { submit(true) }, enabled = !busy && reviewed.isNotEmpty()) {
                    Text(stringResource(R.string.place_merge_confirm_batch, reviewed.size))
                }
                else -> TextButton(onClick = {
                    if (page == MergePage.REVIEW) onDismiss() else { query = ""; page = MergePage.REVIEW }
                }, enabled = !busy) { Text(stringResource(if (page == MergePage.REVIEW) R.string.place_merge_close else R.string.place_merge_back)) }
            }
        },
        dismissButton = {
            if (page == MergePage.CONFIRM || page == MergePage.BATCH) TextButton(
                onClick = { page = MergePage.REVIEW }, enabled = !busy,
            ) { Text(stringResource(R.string.place_merge_back)) }
        },
    )
}

@Composable
private fun MergePlaceLabel(place: PlaceEntity, keep: Boolean) {
    Text(stringResource(if (keep) R.string.place_merge_keep else R.string.place_merge_source, place.nickname),
        style = MaterialTheme.typography.titleSmall)
    Text(place.address ?: stringResource(R.string.place_merge_no_address), style = MaterialTheme.typography.bodySmall)
}
