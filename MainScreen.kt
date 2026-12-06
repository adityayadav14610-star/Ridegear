package com.ridevoice.hd.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridevoice.hd.audio.AudioRouteState
import com.ridevoice.hd.rtc.PeerConnectionState
import com.ridevoice.hd.service.IntercomUiState
import com.ridevoice.hd.service.TriggerMode
import kotlin.math.roundToInt
import kotlin.random.Random

private val BgCanvas = Color(0xFF090D14)
private val SurfaceCard = Color(0xFF131A26)
private val BorderSubtle = Color(0xFF263246)
private val AmberAccent = Color(0xFFF59E0B)
private val EmeraldHd = Color(0xFF16A34A)
private val CrimsonTx = Color(0xFFDC2626)

@Composable
fun MainScreen(
    state: IntercomUiState,
    onCreateOrJoinRoom: (String) -> Unit,
    onLeaveRoom: () -> Unit,
    onEnrollVoice: () -> Unit,
    onTriggerModeChanged: (TriggerMode) -> Unit,
    onSilenceDelayChanged: (Long) -> Unit,
    onManualToggleTalk: () -> Unit
) {
    val context = LocalContext.current
    var roomInput by remember { mutableStateOf("") }
    val isBatteryExempt = remember { isIgnoringBatteryOptimizations(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgCanvas)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Header & Live Bluetooth Profile Readout
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "RideVoice HD",
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold
            )
            val routeLabel = when (state.routeState) {
                AudioRouteState.IDLE_A2DP_HD -> "A2DP HD Stereo · Music Active"
                AudioRouteState.ACQUIRING_VOICE -> "Switching Bluetooth to SCO…"
                AudioRouteState.ACTIVE_VOICE_SCO -> "Intercom Live · Music Paused"
                AudioRouteState.RELEASING_TO_A2DP -> "Restoring HD A2DP Stereo…"
            }
            val routeColor = when (state.routeState) {
                AudioRouteState.IDLE_A2DP_HD -> EmeraldHd
                AudioRouteState.ACTIVE_VOICE_SCO -> CrimsonTx
                else -> AmberAccent
            }
            Surface(
                color = routeColor.copy(alpha = 0.14f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, routeColor.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(routeLabel, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(
                            text = state.headsetName ?: "No Bluetooth Headset",
                            color = Color(0xFF94A3B8),
                            fontSize = 13.sp
                        )
                    }
                    if (state.hangoverRemainingMs > 0L) {
                        Text(
                            text = String.format("%.1fs", state.hangoverRemainingMs / 1000f),
                            color = AmberAccent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp
                        )
                    }
                }
            }
        }

        // Section 1: 4-Digit Room Connection (No Sign-Up)
        Surface(
            color = SurfaceCard,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("2-Rider Room", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

                if (state.peerState == PeerConnectionState.DISCONNECTED) {
                    OutlinedTextField(
                        value = roomInput,
                        onValueChange = { value -> roomInput = value.filter { it.isDigit() }.take(4) },
                        label = { Text("4-Digit Room Code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = AmberAccent,
                            unfocusedBorderColor = BorderSubtle
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                val randomCode = Random.nextInt(1000, 9999).toString()
                                roomInput = randomCode
                                onCreateOrJoinRoom(randomCode)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AmberAccent, contentColor = Color.Black),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                        ) {
                            Text("Create Room", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }

                        OutlinedButton(
                            onClick = { if (roomInput.length == 4) onCreateOrJoinRoom(roomInput) },
                            enabled = roomInput.length == 4,
                            border = BorderStroke(1.dp, AmberAccent),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                        ) {
                            Text("Join Room", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }
                    }
                } else {
                    Text(
                        text = "Room ${state.roomCode} · ${state.peerState.name.replace('_', ' ')}",
                        color = AmberAccent,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )

                    // Giant Glove-Friendly Manual Talk Override Button
                    val isTalking = state.routeState == AudioRouteState.ACTIVE_VOICE_SCO
                    Button(
                        onClick = onManualToggleTalk,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isTalking) CrimsonTx else EmeraldHd,
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(84.dp)
                    ) {
                        Text(
                            text = if (isTalking) "TAP TO CLOSE MIC (RESUME HD MUSIC)" else "TAP TO TALK NOW",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    OutlinedButton(
                        onClick = onLeaveRoom,
                        border = BorderStroke(1.dp, CrimsonTx),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Text("Leave Room", color = CrimsonTx, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    }
                }
            }
        }

        // Section 2: Voice Enrollment & Wind-Noise Pattern Check
        Surface(
            color = SurfaceCard,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Voice Pattern Setup", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (state.voiceProfile != null) {
                        "Voiceprint saved · Pitch ${state.voiceProfile.fundamentalHz.roundToInt()} Hz · Match ${(state.detectorMetrics.patternMatchScore * 100).roundToInt()}%"
                    } else {
                        "Record 4 seconds of your voice so wind & exhaust never trigger the mic."
                    },
                    color = Color(0xFF94A3B8),
                    fontSize = 14.sp
                )

                if (state.isEnrolling) {
                    LinearProgressIndicator(
                        progress = { state.enrollmentProgress },
                        color = AmberAccent,
                        trackColor = BorderSubtle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                    )
                }

                Button(
                    onClick = onEnrollVoice,
                    enabled = !state.isEnrolling,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F2937), contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                ) {
                    Text(
                        text = if (state.isEnrolling) "Speak Naturally (4s)…" else "Record 4s Voice Pattern",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Section 3: Trigger Mode & Silence Delay Settings
        Surface(
            color = SurfaceCard,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Trigger Mode & Timing", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ModeButton(
                        title = "Mode A: Auto-Voice HD",
                        subtitle = "Phone/Collar Mic",
                        selected = state.triggerMode == TriggerMode.AUTO_VOICE_HD,
                        onClick = { onTriggerModeChanged(TriggerMode.AUTO_VOICE_HD) },
                        modifier = Modifier.weight(1f)
                    )
                    ModeButton(
                        title = "Mode B: Helmet Button",
                        subtitle = "100% Pure A2DP",
                        selected = state.triggerMode == TriggerMode.HELMET_BUTTON,
                        onClick = { onTriggerModeChanged(TriggerMode.HELMET_BUTTON) },
                        modifier = Modifier.weight(1f)
                    )
                }

                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Silence Delay (Resume Music)", color = Color(0xFFCBD5E1), fontSize = 14.sp)
                        Text(
                            text = String.format("%.1f s", state.silenceDelayMs / 1000f),
                            color = AmberAccent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                    Slider(
                        value = state.silenceDelayMs / 1000f,
                        onValueChange = { seconds ->
                            val snappedMs = ((seconds * 2f).roundToInt() * 500L).coerceIn(1000L, 5000L)
                            onSilenceDelayChanged(snappedMs)
                        },
                        valueRange = 1.0f..5.0f,
                        steps = 7,
                        colors = SliderDefaults.colors(thumbColor = AmberAccent, activeTrackColor = AmberAccent)
                    )
                }

                if (!isBatteryExempt) {
                    OutlinedButton(
                        onClick = { requestBatteryExemption(context) },
                        border = BorderStroke(1.dp, AmberAccent),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                    ) {
                        Text("Disable Battery Optimization (Pocket Mode)", color = AmberAccent, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeButton(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        color = if (selected) AmberAccent.copy(alpha = 0.16f) else Color(0xFF0E141F),
        border = BorderStroke(1.5.dp, if (selected) AmberAccent else BorderSubtle),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.height(72.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(subtitle, color = Color(0xFF94A3B8), fontSize = 11.sp)
            }
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestBatteryExemption(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    context.startActivity(intent)
}