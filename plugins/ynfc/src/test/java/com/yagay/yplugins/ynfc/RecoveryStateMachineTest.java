package com.yagay.yplugins.ynfc;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class RecoveryStateMachineTest {
    @Test public void inactiveOrAlreadyVerifiedReturnsNone() {
        assertEquals(RecoveryStateMachine.Action.NONE, RecoveryStateMachine.next(null));
        assertEquals(RecoveryStateMachine.Action.NONE, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(false, true, false, true, false, 0, 2)));
        assertEquals(RecoveryStateMachine.Action.NONE, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(true, true, true, true, false, 0, 2)));
    }

    @Test public void prefersExactReplayThenFallbackThenWaitOrFail() {
        assertEquals(RecoveryStateMachine.Action.EXACT_REPLAY, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(true, true, false, true, false, 0, 2)));
        assertEquals(RecoveryStateMachine.Action.FALLBACK_TRIGGER, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(true, true, false, true, true, 0, 2)));
        assertEquals(RecoveryStateMachine.Action.WAIT_FOR_REPLAY, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(true, true, false, false, false, 2, 2)));
        assertEquals(RecoveryStateMachine.Action.MARK_FAILED, RecoveryStateMachine.next(
                new RecoveryStateMachine.Snapshot(true, true, false, false, true, 2, 2)));
    }
}
