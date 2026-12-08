import argparse
from contextlib import nullcontext
from pathlib import Path
import secrets
import tempfile
import unittest
from unittest.mock import patch

import authenticated as harness


class ProtectedSpacesTest(unittest.TestCase):
    serial = "emulator-5560"
    account = ("POST", "account", 200)
    listing = ("GET", "spaces", 200)
    creation = ("POST", "spaces", 201)

    def test_authorized_scenario_requires_real_list_and_create_alongside_ui_success(self):
        for created in (True, False):
            with self.subTest(created=created):
                events, exchanges, approvals = [], [], []

                def instrument(*_):
                    events.extend([self.account, self.listing, self.creation if created else ("POST", "spaces", 409)])
                    exchanges.append(200)
                    approvals.append(("POST", 302, False))

                with (
                    tempfile.TemporaryDirectory() as temporary,
                    patch.object(harness, "stage_logins"),
                    patch.object(harness, "browser_test", side_effect=instrument) as browser,
                    patch.object(harness, "adb", return_value=b"\x89PNG\r\n\x1a\n") as adb,
                ):
                    args = (self.serial, "member", None, events, exchanges, [], approvals, Path(temporary))
                    if created:
                        report = harness.scenario(*args, require_approval=True)
                        self.assertEqual(report["api"], [self.account, self.listing, self.creation])
                        self.assertEqual(report["offlineApprovalCount"], 1)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "did not list and create"):
                            harness.scenario(*args, require_approval=True)
                        adb.assert_not_called()
                    browser.assert_called_once_with(self.serial, "member", "authorized")

    def test_denied_scenario_rejects_even_an_unsuccessful_protected_request(self):
        for request in (None, ("GET", "spaces", 401), ("GET", "invitations", 403)):
            with self.subTest(request=request):
                # Earlier scenarios must not count against this denied attempt.
                events = [self.account, self.listing, self.creation]

                def instrument(*_):
                    if request is not None:
                        events.append(request)

                with (
                    tempfile.TemporaryDirectory() as temporary,
                    patch.object(harness, "stage_logins"),
                    patch.object(harness, "browser_test", side_effect=instrument),
                    patch.object(harness, "adb", return_value=b"\x89PNG\r\n\x1a\n") as adb,
                ):
                    args = (self.serial, "nonmember", None, events, [200], [200], [], Path(temporary))
                    if request is None:
                        self.assertEqual(harness.scenario(*args)["api"], [])
                    else:
                        with self.assertRaisesRegex(RuntimeError, "denied sign-in reached the protected API"):
                            harness.scenario(*args)
                        adb.assert_not_called()

    def test_renewal_requires_both_concurrent_api_reads_and_a_single_refresh_for_them(self):
        for concurrent_reads, concurrent_refreshes in ((2, 1), (1, 1), (2, 2)):
            with self.subTest(reads=concurrent_reads, refreshes=concurrent_refreshes):
                events, refreshes = [], []

                def instrument(_, test, result, *, access_seconds):
                    if test == "restoreAndRenewConcurrently":
                        events.extend([self.account, self.listing, ("GET", "detail", 200)])
                        events.extend([self.listing] * concurrent_reads)
                        refreshes.extend([200] * (1 + concurrent_refreshes))
                    elif test == "restoreAgain":
                        events.extend([self.account, self.listing])
                        refreshes.append(200)
                    else:
                        self.assertEqual(test, "restoreRejected")
                        refreshes.append(400)

                with (
                    patch.object(harness, "adb"),
                    patch.object(harness, "browser_test", side_effect=instrument),
                    patch.object(harness, "redis_integer", return_value=2),
                ):
                    args = (self.serial, events, [], refreshes, 1234, None)
                    if (concurrent_reads, concurrent_refreshes) == (2, 1):
                        report = harness.renewal_scenario(*args)
                        self.assertEqual(report["refreshStatuses"], [200, 200, 200, 400])
                        self.assertEqual(report["api"].count(self.listing), 4)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "restoreAndRenewConcurrently: unexpected"):
                            harness.renewal_scenario(*args)


class ShoppingProxyTest(unittest.TestCase):
    def test_only_exact_shopping_paths_route_to_the_fixture_api(self):
        identifier = "10000000-0000-0000-0000-000000000001"
        carts = f"/api/v1/spaces/{identifier}/shopping/carts"
        for suffix, route in (
            ("", "shopping_carts"), (f"/{identifier}", "shopping_cart"),
            (f"/{identifier}/items", "shopping_items"), (f"/{identifier}/items/{identifier}", "shopping_item"),
            ("/wrong", None), (f"/{identifier}/items/{identifier}/extra", None),
        ):
            with self.subTest(suffix=suffix):
                self.assertEqual(harness.api_route(carts + suffix), route)


class DesignSessionTest(unittest.TestCase):
    def test_design_dispatches_to_manual_session_without_building_or_running_acceptance(self):
        issuer = Path("/local/issuer")
        args = argparse.Namespace(design=True, serial=["emulator-5554"], skip_build=True,
                                  sign_in_only=False, code_only=False, issuer_binary=issuer)
        with (
            patch.object(harness.argparse.ArgumentParser, "parse_args", return_value=args),
            patch.object(harness.os, "umask"),
            patch.object(harness, "assert_target") as validate,
            patch.object(harness, "serve_design", return_value=0) as serve,
            patch.object(harness, "run") as run,
        ):
            self.assertEqual(harness.main(), 0)
        validate.assert_called_once_with("emulator-5554", design=True)
        serve.assert_called_once_with("emulator-5554", issuer)
        run.assert_not_called()

    def test_design_target_accepts_studio_serial_but_rejects_unrelated_avds(self):
        replies = [b"hibi-api36\nOK\n", b"1", b"36", b"BE2A.250530.026.F3", b"13894323", b"1", b"0", b""]
        with patch.object(harness, "adb", side_effect=replies) as adb:
            harness.assert_target("emulator-5554", design=True)
            self.assertTrue(all(call.args[0] == "emulator-5554" for call in adb.call_args_list))
            self.assertEqual(adb.call_args.args[1:], ("reverse", "--list"))
        with patch.object(harness, "adb", return_value=b"another-avd\nOK\n") as adb:
            with self.assertRaisesRegex(RuntimeError, "dedicated"):
                harness.assert_target("emulator-5554", design=True)
            adb.assert_called_once_with("emulator-5554", "emu", "avd", "name")
            with self.assertRaisesRegex(RuntimeError, "explicit adb serial"):
                harness.assert_target("physical-device", design=True)
            self.assertEqual(adb.call_count, 1)

    def test_interrupt_exits_the_manual_service_and_emulator_contexts(self):
        events = []

        class Session:
            def __init__(self, name, value=None):
                self.name, self.value = name, value

            def __enter__(self):
                events.append(f"start {self.name}")
                return self.value

            def __exit__(self, *_):
                events.append(f"stop {self.name}")

        with (
            patch.object(harness.sys.stdin, "isatty", return_value=True),
            patch.object(harness, "getpass", return_value=secrets.token_hex(18)),
            patch.object(harness, "postgres_fixture", return_value=nullcontext()),
            patch.object(harness, "redis_fixture", return_value=nullcontext((1234, None))),
            patch.object(harness, "services", return_value=Session("server", ("12345678.0",))),
            patch.object(harness, "emulator", return_value=Session("emulator")) as emulator,
            patch.object(harness.threading, "Event") as event,
            patch("builtins.print"),
        ):
            event.return_value.wait.side_effect = KeyboardInterrupt
            self.assertEqual(harness.serve_design("emulator-5554", Path("/local/issuer")), 0)
        self.assertEqual(events, ["start server", "start emulator", "stop emulator", "stop server"])
        self.assertEqual(emulator.call_args.args[2], "12345678.0")
        self.assertEqual(emulator.call_args.kwargs, {"design": True})
