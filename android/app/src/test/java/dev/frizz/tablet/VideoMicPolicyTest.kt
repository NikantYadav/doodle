package dev.frizz.tablet

import dev.frizz.tablet.media.MediaAction
import dev.frizz.tablet.media.VideoMicPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMicPolicyTest {
    @Test fun openingAVideoMutesTheMicUntilTheNextConversation() {
        val p = VideoMicPolicy()
        p.onConversationStart(); assertFalse(p.latched)
        p.onVideoOpened(); assertTrue(p.latched)
        p.onPlayerState(true); p.onPlayerState(false); assertTrue(p.latched)     // a buffering gap does not reopen it
        p.onConversationEnd()
        p.onConversationStart(); assertFalse(p.latched)
    }

    @Test fun wakingDuringAVideoStillHearsTheUser() {
        val p = VideoMicPolicy()
        p.onPlayerState(true)
        p.onConversationStart()
        p.onPlayerState(true); assertFalse(p.latched)                            // repeated state before our pause lands
        p.onPlayerState(false); assertFalse(p.latched)
        p.onCommand(MediaAction.PAUSE); p.onCommand(MediaAction.STOP); assertFalse(p.latched)
        p.onCommand(MediaAction.FORWARD); assertTrue(p.latched)
    }

    @Test fun tappingPlayDuringAConversationMutes() {
        val p = VideoMicPolicy()
        p.onConversationStart(); p.onPlayerState(true); assertTrue(p.latched)
    }

    @Test fun playbackOutsideAConversationDoesNotLatch() {
        val p = VideoMicPolicy()
        p.onVideoOpened(); p.onPlayerState(true); p.onCommand(MediaAction.PLAY); assertFalse(p.latched)
    }
}
