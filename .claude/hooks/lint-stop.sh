#!/usr/bin/env bash
# Stop hook: run bb lint and feed failures back to Claude as blocking feedback.
# Exit 0 = lint passed, Claude stops normally.
# Exit 2 = lint failed (blocking), stderr is fed back to Claude to fix before stopping.

bb lint 1>&2 && exit 0 || exit 2
