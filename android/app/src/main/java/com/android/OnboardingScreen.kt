package com.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.ui.GeckoIcon
import com.android.ui.GeckoSymbol
import com.android.ui.theme.BgPrimary
import com.android.ui.theme.BorderSubtle
import com.android.ui.theme.GeckoGreen
import com.android.ui.theme.GeckoOnGreen
import com.android.ui.theme.SurfaceCard
import com.android.ui.theme.SurfaceElevated
import com.android.ui.theme.TextDisabled
import com.android.ui.theme.TextPrimary
import com.android.ui.theme.TextSecondary

/** W01: First-launch onboarding without role choice or forced wallet connection (FR-019). */
@Composable
fun OnboardingScreen(network: Network, onDone: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgPrimary)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 40.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            NetworkBadgePill(network, modifier = Modifier.align(Alignment.End))
            Spacer(Modifier.height(12.dp))
            GeckoTapLogo()
            Spacer(Modifier.height(24.dp))
            Text(
                text = "GeckoTap",
                color = TextPrimary,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Get paid in USDC. Pay with any token.",
                color = TextSecondary,
                fontSize = 15.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(40.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                PromiseRow(
                    symbol = GeckoSymbol.SHIELD,
                    title = "Non-custodial",
                    body = "Funds move wallet to wallet. We never hold your keys or your money.",
                )
                PromiseRow(
                    symbol = GeckoSymbol.CHECK_CIRCLE,
                    title = "Exact USDC",
                    body = "The merchant receives the exact amount asked, or the payment does not happen.",
                )
                PromiseRow(
                    symbol = GeckoSymbol.ACCOUNT_BALANCE_WALLET,
                    title = "You approve everything",
                    body = "Every payment shows its full cost first and needs your approval in your wallet.",
                )
            }
            Spacer(Modifier.weight(1f, fill = true))
            Spacer(Modifier.height(28.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                GeckoIcon(GeckoSymbol.INFO, TextSecondary, size = 18.dp, modifier = Modifier.padding(top = 2.dp))
                Text(
                    text = "You can connect a wallet later, only when you receive or pay.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = "Market data by CoinGecko",
                color = TextDisabled,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPrimary)
                .padding(horizontal = 24.dp)
                .padding(top = 8.dp, bottom = 24.dp),
        ) {
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(containerColor = GeckoGreen, contentColor = GeckoOnGreen),
                contentPadding = PaddingValues(horizontal = 20.dp),
            ) {
                Text("Get started", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PromiseRow(symbol: GeckoSymbol, title: String, body: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier.padding(top = 2.dp).size(44.dp).background(SurfaceElevated, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            GeckoIcon(symbol, GeckoGreen, size = 22.dp)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(body, color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

/** 72dp rounded-square container with gecko tail curling around a small QR mark (W01 Stitch vector). */
@Composable
fun GeckoTapLogo(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.size(72.dp),
        shape = RoundedCornerShape(16.dp),
        color = SurfaceCard,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        Canvas(Modifier.fillMaxSize().padding(15.dp)) {
            val u = size.minDimension / 42f
            fun pt(x: Float, y: Float) = Offset(x * u, y * u)
            val tail = Path().apply {
                moveTo(33.5f * u, 14.5f * u)
                cubicTo(35.5f * u, 18.5f * u, 34.8f * u, 25.5f * u, 29.5f * u, 30.2f * u)
                cubicTo(24.2f * u, 34.9f * u, 16.2f * u, 35.5f * u, 11.2f * u, 30.8f * u)
                cubicTo(6.8f * u, 26.7f * u, 6.8f * u, 19.6f * u, 10.5f * u, 14.8f * u)
                cubicTo(13.5f * u, 10.9f * u, 18.8f * u, 9.8f * u, 23.2f * u, 11.5f * u)
            }
            drawPath(tail, GeckoGreen, style = Stroke(width = 2.75f * u, cap = StrokeCap.Round))
            drawCircle(GeckoGreen, radius = 1.5f * u, center = pt(33.5f, 14.5f))
            val finder = Stroke(width = 1.6f * u)
            drawRoundRect(GeckoGreen, pt(14.5f, 15.5f), Size(5f * u, 5f * u), CornerRadius(u, u), style = finder)
            drawRoundRect(GeckoGreen, pt(22.5f, 15.5f), Size(5f * u, 5f * u), CornerRadius(u, u), style = finder)
            drawRoundRect(GeckoGreen, pt(14.5f, 23.5f), Size(5f * u, 5f * u), CornerRadius(u, u), style = finder)
            for ((x, y) in listOf(22.5f to 23.5f, 25.5f to 26.5f, 25.5f to 23.5f, 22.5f to 26.5f)) {
                drawRoundRect(GeckoGreen, pt(x, y), Size(2f * u, 2f * u), CornerRadius(0.5f * u, 0.5f * u))
            }
        }
    }
}
