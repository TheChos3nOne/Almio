package com.stremio.mobile.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stremio.mobile.core.theme.AccentGreen
import com.stremio.mobile.core.theme.AccentPurple
import com.stremio.mobile.core.theme.MutedText
import com.stremio.mobile.core.theme.ScreenGutter
import com.stremio.mobile.core.theme.StremioBorderRadius
import com.stremio.mobile.core.theme.StremioOverlayColor
import com.stremio.mobile.core.theme.StremioPrimaryFg

@Composable
fun BoardHeader(
    onOpenSearch: () -> Unit,
    partyRoomCode: String? = null,
    partyUnreadCount: Int = 0,
    onOpenParty: () -> Unit = {},
) {
    val theme = LocalGlobalUiTheme.current
    if (theme.isPlayStore) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ScreenGutter, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StremioMark(
                modifier = Modifier.size(38.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    .clip(RoundedCornerShape(StremioBorderRadius))
                    .background(StremioOverlayColor)
                    .clickable(onClick = onOpenSearch)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Search or paste link",
                    color = MutedText.copy(alpha = 0.72f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = StremioPrimaryFg.copy(alpha = 0.72f),
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            PartyHeaderPill(
                roomCode = partyRoomCode,
                unreadCount = partyUnreadCount,
                onClick = onOpenParty,
            )
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 11.dp, top = 6.dp, end = ScreenGutter),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StremioMark(
            modifier = Modifier
                .padding(start = 5.dp)
                .size(44.dp),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = "ALMIO",
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Normal,
        )
        Spacer(modifier = Modifier.weight(1f))
        PartyHeaderPill(
            roomCode = partyRoomCode,
            unreadCount = partyUnreadCount,
            onClick = onOpenParty,
        )
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(44.dp)
                .clickable(onClick = onOpenSearch),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = "Search",
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun PartyHeaderPill(
    roomCode: String?,
    unreadCount: Int,
    onClick: () -> Unit,
) {
    val active = !roomCode.isNullOrBlank()
    Row(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) AccentPurple.copy(alpha = 0.28f) else StremioOverlayColor)
            .border(
                width = 1.dp,
                color = if (active) AccentPurple.copy(alpha = 0.7f) else Color(0x28FFFFFF),
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AccentGreen),
            )
        }
        Icon(
            imageVector = Icons.Outlined.Groups,
            contentDescription = "PartySync",
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = if (active) roomCode else "Party",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (unreadCount > 0) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AccentPurple),
            )
        }
    }
}
