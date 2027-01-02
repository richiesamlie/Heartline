// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.heartline.bubbles.icons.ExpandLess
import com.heartline.bubbles.icons.ExpandMore
import com.heartline.phone.R
import com.heartline.phone.ui.theme.LocalReduceMotion
import kotlin.math.sin
import kotlinx.coroutines.delay

internal fun secondsLeft(due: Long, now: Long): Long = ((due - now).coerceIn(0L, 60_000L) + 999L) / 1_000L

@Composable
internal fun Countdown(
    title: String,
    due: Long,
    simulation: Boolean,
    cancel: () -> Unit,
    send: () -> Unit,
    floating: Boolean = false,
    previewSeconds: Long? = null,
    location: String? = null,
) {
    val preview = previewSeconds != null || LocalInspectionMode.current
    val reduced = LocalReduceMotion.current || preview || !ValueAnimator.areAnimatorsEnabled()
    var expanded by rememberSaveable(due, floating) { mutableStateOf(!floating && reduced) }
    var seconds by remember(due) { mutableLongStateOf(if (preview) previewSeconds ?: 60L else secondsLeft(due, SystemClock.elapsedRealtime())) }
    val entrance = remember(due) { Animatable(if (reduced) 1f else 0.4f) }
    LaunchedEffect(due, reduced) {
        if (reduced) {
            entrance.snapTo(1f)
        } else {
            entrance.animateTo(1f, spring(0.73f, 450f))
            if (!floating) expanded = true
        }
    }
    val onExpired by rememberUpdatedState(cancel)
    LaunchedEffect(due) {
        if (preview) return@LaunchedEffect
        while (seconds > 0L) {
            delay(100)
            seconds = secondsLeft(due, SystemClock.elapsedRealtime())
        }
        if (simulation) onExpired()
    }
    val accent = if (simulation) Color(0xFF61E6C0) else Color(0xFFFF627B)
    val motion = if (reduced) Modifier else Modifier.animateContentSize(spring(0.83f, 420f), Alignment.TopCenter)
    val progress by animateFloatAsState(seconds / 60f, tween(if (reduced) 0 else 950, easing = LinearEasing), label = "Deadline")
    Box(Modifier.wrapContentSize(), contentAlignment = Alignment.TopCenter) {
        Surface(
            modifier = Modifier.widthIn(max = 400.dp).graphicsLayer {
                alpha = entrance.value.coerceIn(0f, 1f)
                scaleX = 0.68f + entrance.value * 0.32f
                scaleY = 0.58f + entrance.value * 0.42f
                translationY = -12.dp.toPx() * (1f - entrance.value)
            },
            shape = RoundedCornerShape(30.dp),
            color = Color(0xFF060608),
            contentColor = Color.White,
            shadowElevation = 10.dp,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        ) {
            Column(motion.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                        val beat = if (reduced || seconds == 0L) {
                            null
                        } else {
                            rememberInfiniteTransition(label = "Pulse").animateFloat(
                                1f,
                                1.18f,
                                infiniteRepeatable(
                                    keyframes {
                                        durationMillis = 1300
                                        1.18f at 140
                                        1f at 280
                                        1.10f at 410
                                        1f at 570
                                        1f at 1300
                                    },
                                ),
                                label = "Heart",
                            )
                        }
                        Canvas(Modifier.size(34.dp)) {
                            val stroke = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round)
                            drawCircle(accent.copy(alpha = 0.18f), style = stroke)
                            drawArc(accent, -90f, 360f * progress, false, style = stroke)
                        }
                        Icon(
                            Icons.Rounded.Favorite,
                            null,
                            Modifier.size(16.dp).graphicsLayer {
                                scaleX = beat?.value ?: 1f
                                scaleY = scaleX
                            },
                            tint = accent,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(if (simulation) R.string.emergency_island_practice else R.string.emergency_island_sos),
                        color = accent,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.widthIn(max = 108.dp),
                    )
                    if (expanded && LocalDensity.current.fontScale <= 1.3f) {
                        val phase = if (reduced) {
                            null
                        } else {
                            rememberInfiniteTransition(label = "Signal").animateFloat(
                                0f,
                                6.283185f,
                                infiniteRepeatable(tween(1100, easing = LinearEasing)),
                                label = "Sweep",
                            )
                        }
                        Canvas(Modifier.weight(1f).height(24.dp).padding(horizontal = 12.dp)) {
                            repeat(13) { index ->
                                val x = size.width * (index + 0.5f) / 13
                                val wave = sin(index * 0.82f - (phase?.value ?: 0f))
                                val h = (0.13f + wave * wave * 0.73f) * size.height / 2
                                drawLine(
                                    accent,
                                    center.copy(x = x, y = center.y - h),
                                    center.copy(x = x, y = center.y + h),
                                    strokeWidth = minOf(2.5.dp.toPx(), size.width / 20),
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                    } else {
                        Spacer(Modifier.width(14.dp))
                    }
                    AnimatedContent(
                        seconds,
                        transitionSpec = {
                            if (reduced) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (slideInVertically { it / 2 } + fadeIn(tween(160))) togetherWith
                                    (slideOutVertically { -it / 2 } + fadeOut(tween(120)))
                            }
                        },
                        label = "Seconds",
                    ) {
                        Text(
                            "${it / 60}:${(it % 60).toString().padStart(2, '0')}",
                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                    IconButton(onClick = { expanded = !expanded }) {
                        Icon(
                            if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            stringResource(if (expanded) R.string.emergency_island_collapse else R.string.emergency_island_expand),
                        )
                    }
                }
                if (expanded) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            when {
                                simulation -> stringResource(R.string.emergency_island_simulation_title)
                                floating -> stringResource(R.string.emergency_island_floating_title)
                                else -> title
                            },
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            stringResource(
                                when {
                                    simulation -> R.string.emergency_island_simulation_body
                                    seconds == 0L -> R.string.emergency_island_check_delivery
                                    else -> R.string.emergency_island_sending_body
                                },
                            ),
                            color = Color(0xFFCBCBD1),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (!simulation && !floating && location != null) {
                            Text(location, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (seconds > 0L) {
                            Button(
                                onClick = cancel,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black),
                            ) {
                                Text(stringResource(if (simulation) R.string.emergency_action_stop_practice else R.string.emergency_action_safe_cancel))
                            }
                        }
                        if (!simulation && seconds > 0L) {
                            OutlinedButton(onClick = send, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(
                                    stringResource(if (floating) R.string.emergency_action_open_heartline else R.string.emergency_action_send_now),
                                    color = if (floating) Color.White else accent,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
