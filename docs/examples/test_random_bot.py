"""Run with: python -m unittest discover -s docs/examples -p 'test_*.py'"""

import copy
import unittest
from unittest.mock import patch

import random_bot


class PollingFreshnessTest(unittest.TestCase):
    def setUp(self):
        self.listing = {"gameId": "game", "seat": "White", "activeSeat": "White",
                        "dicePending": True, "version": 4}
        self.state = {"version": 4, "dfen": "position with dice", "dicePending": True,
                      "activeSeat": "White"}
        self.moves = {"version": 4, "dfen": "position with dice", "dicePending": True,
                      "legalMoves": {"a2a3": {"b2b3": {}}}}

    def poll(self, state, moves):
        posts = []

        def api(method, path, token=None, body=None, params=""):
            if method == "POST":
                posts.append(body)
                return {"applied": True}
            if path == "/bot/games":
                return {"games": [self.listing]}
            return moves if path.endswith("/moves") else state

        with patch.object(random_bot, "api", side_effect=api), patch("builtins.print"):
            self.assertTrue(random_bot.play_if_my_turn({"token": "test"}, "test"))
        return posts

    def test_inline_fields_do_not_replace_authoritative_tree(self):
        for inline in ("absent", None, {"old": {}}):
            with self.subTest(inline=inline):
                state = copy.deepcopy(self.state)
                if inline != "absent":
                    state["legalMoves"] = inline
                self.assertEqual(self.poll(state, self.moves), [{"moves": ["a2a3", "b2b3"]}])

    def test_stale_or_unavailable_data_never_submits(self):
        cases = []
        for side, key, value in (("state", "version", 3), ("moves", "version", 3),
                                 ("moves", "dfen", "old"), ("state", "dfen", None),
                                 ("state", "dicePending", False), ("moves", "dicePending", False),
                                 ("state", "activeSeat", "Black"), ("moves", "legalMoves", None)):
            state, moves = copy.deepcopy(self.state), copy.deepcopy(self.moves)
            (state if side == "state" else moves)[key] = value
            cases.append((side, key, state, moves))
        cases.extend([("state", "missing", {}, self.moves), ("moves", "missing", self.state, {})])
        for side, key, state, moves in cases:
            with self.subTest(side=side, key=key):
                self.assertEqual(self.poll(state, moves), [])

    def test_matching_empty_tree_is_a_forced_pass(self):
        moves = dict(self.moves, legalMoves={})
        self.assertEqual(self.poll(self.state, moves), [])


if __name__ == "__main__":
    unittest.main()
