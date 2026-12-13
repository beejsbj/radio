"""Cockpit Radio's platform plugin for Hermes Agent. See adapter.py."""


def register(ctx):
    # Imported here so discovery stays cheap and the Hermes-free modules (contract, keys, hub,
    # server) can be imported and tested without Hermes Agent.
    from .adapter import register as _register

    _register(ctx)
