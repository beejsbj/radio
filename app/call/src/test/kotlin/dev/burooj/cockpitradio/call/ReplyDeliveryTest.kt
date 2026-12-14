package dev.burooj.cockpitradio.call

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What happens to a bot's reply (T-224): it comes back in the form of the message it answers, and
 * only a voice reply is ever played. A typed message's reply never plays by itself.
 */
class ReplyDeliveryTest {
    private val headset = OutputRoute(headset = true, speakerOn = false)
    private val speaker = OutputRoute(headset = false, speakerOn = true)
    private val nothing = OutputRoute(headset = false, speakerOn = false)

    @Test
    fun `a reply comes back in the form of the message it answers`() {
        assertEquals(ReplyForm.Voice, ReplyDelivery.formAnswering(MessageKinds.VOICE_MESSAGE))
        assertEquals(ReplyForm.Text, ReplyDelivery.formAnswering(MessageKinds.TEXT))
        // A call speaks its own replies: answering its turns in voice too would say everything twice.
        assertEquals(ReplyForm.Text, ReplyDelivery.formAnswering(MessageKinds.VOICE_TURN))
    }

    @Test
    fun `a voice reply plays by itself on a headset or with the speaker on`() {
        assertEquals(ReplyPlan.AutoPlay, ReplyDelivery.plan(ReplyForm.Voice, headset, conversationOpen = false))
        assertEquals(ReplyPlan.AutoPlay, ReplyDelivery.plan(ReplyForm.Voice, speaker, conversationOpen = false))
        assertEquals(ReplyPlan.AutoPlay, ReplyDelivery.plan(ReplyForm.Voice, OutputRoute(true, true), conversationOpen = true))
    }

    @Test
    fun `otherwise a voice reply arrives as a notification that plays when tapped`() {
        assertEquals(ReplyPlan.Notify, ReplyDelivery.plan(ReplyForm.Voice, nothing, conversationOpen = false))
    }

    @Test
    fun `with the conversation open and no headset or speaker the reply is shown with a play button, not a notification`() {
        assertEquals(ReplyPlan.ShowWithPlay, ReplyDelivery.plan(ReplyForm.Voice, nothing, conversationOpen = true))
    }

    @Test
    fun `a text reply never plays by itself whatever is connected`() {
        for (route in listOf(headset, speaker, nothing, OutputRoute(true, true))) {
            for (open in listOf(true, false)) {
                assertEquals("$route open=$open", ReplyPlan.ShowOnly, ReplyDelivery.plan(ReplyForm.Text, route, conversationOpen = open))
            }
        }
    }

    @Test
    fun `an unknown kind is a text reply`() {
        assertEquals(ReplyForm.Text, ReplyDelivery.formOfReply(null))
        assertEquals(ReplyForm.Text, ReplyDelivery.formOfReply("text"))
        assertEquals(ReplyForm.Text, ReplyDelivery.formOfReply("some_future_kind"))
        assertEquals(ReplyForm.Voice, ReplyDelivery.formOfReply(MessageKinds.VOICE_REPLY))
    }
}
