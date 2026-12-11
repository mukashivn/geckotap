package com.android.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.R

/** Material Symbols Outlined vector assets bundled from Google Fonts (design-map.md icons token). */
enum class GeckoSymbol(@DrawableRes val resId: Int) {
    ACCOUNT_BALANCE_WALLET(R.drawable.ms_account_balance_wallet),
    ALT_ROUTE(R.drawable.ms_alt_route),
    ARROW_BACK(R.drawable.ms_arrow_back),
    ARROW_FORWARD(R.drawable.ms_arrow_forward),
    ATTACH_MONEY(R.drawable.ms_attach_money),
    BACKSPACE(R.drawable.ms_backspace),
    BLOCK(R.drawable.ms_block),
    CANCEL(R.drawable.ms_cancel),
    CHECK(R.drawable.ms_check),
    CHECK_CIRCLE(R.drawable.ms_check_circle),
    CHEVRON_RIGHT(R.drawable.ms_chevron_right),
    CLOSE(R.drawable.ms_close),
    CLOUD_OFF(R.drawable.ms_cloud_off),
    CONTENT_COPY(R.drawable.ms_content_copy),
    CONTENT_PASTE(R.drawable.ms_content_paste),
    CONTRAST(R.drawable.ms_contrast),
    DONUT_LARGE(R.drawable.ms_donut_large),
    EDIT_NOTE(R.drawable.ms_edit_note),
    ERROR(R.drawable.ms_error),
    ERROR_OUTLINE(R.drawable.ms_error_outline),
    EXPAND_MORE(R.drawable.ms_expand_more),
    FLASHLIGHT_OFF(R.drawable.ms_flashlight_off),
    FLASHLIGHT_ON(R.drawable.ms_flashlight_on),
    GPP_BAD(R.drawable.ms_gpp_bad),
    GPP_MAYBE(R.drawable.ms_gpp_maybe),
    HISTORY(R.drawable.ms_history),
    INFO(R.drawable.ms_info),
    LINK_OFF(R.drawable.ms_link_off),
    LOGOUT(R.drawable.ms_logout),
    NO_PHOTOGRAPHY(R.drawable.ms_no_photography),
    OPEN_IN_NEW(R.drawable.ms_open_in_new),
    PAID(R.drawable.ms_paid),
    PAYMENTS(R.drawable.ms_payments),
    PRIORITY_HIGH(R.drawable.ms_priority_high),
    PROGRESS_ACTIVITY(R.drawable.ms_progress_activity),
    PUBLIC(R.drawable.ms_public),
    PUBLISHED_WITH_CHANGES(R.drawable.ms_published_with_changes),
    QR_CODE_2(R.drawable.ms_qr_code_2),
    QR_CODE_SCANNER(R.drawable.ms_qr_code_scanner),
    RADIO_BUTTON_CHECKED(R.drawable.ms_radio_button_checked),
    RADIO_BUTTON_UNCHECKED(R.drawable.ms_radio_button_unchecked),
    RECEIPT_LONG(R.drawable.ms_receipt_long),
    REFRESH(R.drawable.ms_refresh),
    REMOVE(R.drawable.ms_remove),
    SAVE_ALT(R.drawable.ms_save_alt),
    SCHEDULE(R.drawable.ms_schedule),
    SETTINGS(R.drawable.ms_settings),
    SHARE(R.drawable.ms_share),
    SHIELD(R.drawable.ms_shield),
    STOREFRONT(R.drawable.ms_storefront),
    SWAP_HORIZ(R.drawable.ms_swap_horiz),
    TASK_ALT(R.drawable.ms_task_alt),
    TOLL(R.drawable.ms_toll),
    VERIFIED_USER(R.drawable.ms_verified_user),
    WALLET(R.drawable.ms_wallet),
    WARNING(R.drawable.ms_warning),
    WIFI(R.drawable.ms_wifi),
    WIFI_OFF(R.drawable.ms_wifi_off),
}

@Composable
fun GeckoIcon(
    symbol: GeckoSymbol,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    contentDescription: String? = null,
) {
    Icon(
        painter = painterResource(symbol.resId),
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size),
    )
}
