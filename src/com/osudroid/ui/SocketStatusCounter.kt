package com.osudroid.ui

import com.reco1l.andengine.Anchor
import com.reco1l.andengine.UIEngine
import com.reco1l.andengine.shape.UIBox
import com.reco1l.andengine.text.UIText
import com.reco1l.framework.Color4
import com.reco1l.framework.math.Vec4
import ru.nsu.ccfit.zuev.osu.ResourceManager
import ru.nsu.ccfit.zuev.osu.online.OnlineManager

class SocketStatusCounter : UIText() {
    init {
        font = ResourceManager.getInstance().getFont("smallFont")
        padding = Vec4(8f, 4f)
        anchor = Anchor.BottomRight
        origin = Anchor.BottomRight
        alignment = Anchor.Center

        background = UIBox().apply {
            cornerRadius = 8f
            applyTheme = {
                color = Color4(0x000000) * 0.2f
                alpha = 0.85f
            }
        }

        text = "Socket: DISCONNECTED"
    }

    override fun onManagedUpdate(deltaTimeSec: Float) {
        val state = OnlineManager.getInstance().getSocketConnectionStateLabel()
        text = "Socket: $state"
        super.onManagedUpdate(deltaTimeSec)
    }
}
