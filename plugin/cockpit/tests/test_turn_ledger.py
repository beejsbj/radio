"""The ledger behind "stop this one turn" (T-301): Hermes-free."""

from cockpit.turn_ledger import FINISHED, RUNNING, TurnLedger


def test_a_running_turn_is_found_with_its_session_and_an_unknown_one_is_not():
    ledger = TurnLedger()
    ledger.start("otto", "t_a", "agent:main:cockpit:dm:otto")
    assert ledger.lookup("otto", "t_a") == (RUNNING, "agent:main:cockpit:dm:otto")
    assert ledger.lookup("otto", "t_x") is None
    assert ledger.lookup("rose", "t_a") is None  # another bot's id


def test_a_finished_turn_is_remembered_and_the_next_turn_is_another_id():
    ledger = TurnLedger()
    ledger.start("otto", "t_a", "k")
    ledger.finish("otto")
    ledger.start("otto", "t_b", "k")
    assert ledger.lookup("otto", "t_a") == (FINISHED, None)
    assert ledger.lookup("otto", "t_b") == (RUNNING, "k")


def test_a_turn_whose_completion_never_came_is_retired_by_the_next():
    ledger = TurnLedger()
    ledger.start("otto", "t_a", "k")
    ledger.start("otto", "t_b", "k")
    assert ledger.lookup("otto", "t_a") == (FINISHED, None)


def test_retiring_a_session_ends_the_turn_running_in_it_and_no_other():
    ledger = TurnLedger()
    ledger.start("otto", "t_a", "key-otto")
    ledger.start("rose", "t_r", "key-rose")
    assert ledger.retire_session("key-otto") == ["otto"]
    assert ledger.lookup("otto", "t_a") == (FINISHED, None)
    assert ledger.lookup("rose", "t_r") == (RUNNING, "key-rose")
    assert ledger.retire_session("key-unknown") == []  # nothing runs there: nothing happens
    assert ledger.lookup("rose", "t_r") == (RUNNING, "key-rose")


def test_finishing_with_nothing_running_does_nothing():
    ledger = TurnLedger()
    ledger.finish("otto")
    assert ledger.lookup("otto", "t_a") is None


def test_only_the_latest_finished_turns_are_remembered():
    ledger = TurnLedger()
    for n in range(TurnLedger.REMEMBERED_PER_BOT + 5):
        ledger.start("otto", f"t_{n}", "k")
        ledger.finish("otto")
    assert ledger.lookup("otto", "t_0") is None
    assert ledger.lookup("otto", f"t_{TurnLedger.REMEMBERED_PER_BOT + 4}") == (FINISHED, None)
