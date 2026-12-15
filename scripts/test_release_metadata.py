"""Exercise release packaging and recovery without signing keys or network access."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch
import zipfile
import release_metadata as release


class ReleaseWorkflowPolicyTest(unittest.TestCase):
    def test_pending_metadata_prs_scan_all_pages_and_ignore_forks(self):
        same_repo = dict(state="open", number=31,
                         base=dict(ref="main", repo=dict(full_name="Example/Repo")),
                         head=dict(ref="release-metadata-beta", repo=dict(full_name="example/repo")))
        first_page = [dict(state="open", number=n,
                           base=dict(ref="main", repo=dict(full_name="example/repo")),
                           head=dict(ref=f"feature-{n}", repo=dict(full_name="example/repo")))
                      for n in range(30)]
        pages = [first_page, [same_repo,
                              dict(same_repo, number=32, head=dict(ref="release-metadata-fork",
                                                                   repo=dict(full_name="attacker/repo"))),
                              dict(same_repo, number=33, base=dict(ref="other", repo=dict(full_name="example/repo")))]]
        matches = release.pending_metadata_prs(pages, "example/repo")
        self.assertEqual([item["number"] for item in matches], [31])

        with patch.object(release.subprocess, "check_output", return_value='[[{}],[{}]]') as call, \
                patch("builtins.print") as output:
            release.check_pending_metadata_prs("example/repo")
        self.assertIn("--paginate", call.call_args.args[0])
        self.assertIn("per_page=100", call.call_args.args[0][-1])
        output.assert_called_once_with(0)

    def test_legacy_beta_cleanup_matches_only_exact_release_tag_branches(self):
        def pull(number, branch, *, base="main", state="open", head_repo="example/repo"):
            return dict(number=number, state=state,
                        base=dict(ref=base, repo=dict(full_name="example/repo")),
                        head=dict(ref=branch, repo=dict(full_name=head_repo)))
        pages = [[pull(1, "release-metadata-v1.5.2-beta.1"),
                  pull(2, "release-metadata-v1.5.2-BETA-2"),
                  pull(3, "release-metadata-validation-beta"),
                  pull(4, "release-metadata-v1.5.2-beta.1-extra"),
                  pull(5, "release-metadata-v1.5.2"),
                  pull(6, "release-metadata-v1.5.2-beta.1", head_repo="fork/repo"),
                  pull(7, "release-metadata-v1.5.2-beta.1", state="closed"),
                  pull(8, "release-metadata-v2.0.0-beta.1")],
                 [pull(9, "release-metadata-v1.5.2-beta.1", base="develop"),
                  pull(10, "release-metadata-v1.5.2-beta.2"),
                  pull(11, "release-metadata-beta")]]
        published = [[dict(tag_name="v1.5.2-beta.1", draft=False, prerelease=True),
                      dict(tag_name="v2.0.0-beta.1", draft=True, prerelease=True)],
                     [dict(tag_name="v1.5.2-BETA-2", draft=False, prerelease=True),
                      dict(tag_name="v1.5.2-beta.1-extra", draft=False, prerelease=False)]]
        matches = release.legacy_beta_metadata_prs(pages, "example/repo", published)
        self.assertEqual([item["number"] for item in matches], [1, 2])
        self.assertEqual(release.legacy_beta_metadata_prs(pages, "example/repo", [[]]), [])
        with self.assertRaisesRegex(ValueError, "Invalid published release pages"):
            release.legacy_beta_metadata_prs(pages, "example/repo", published[0])

    def test_release_requires_successful_build_and_sign_or_a_published_tag(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        build = workflow.split("  build:\n", 1)[1].split("  sign:\n", 1)[0]
        sign = workflow.split("  sign:\n", 1)[1].split("  release:\n", 1)[0]
        release_job = workflow.split("  release:\n", 1)[1].split("  reconcile-latest:\n", 1)[0]
        for job in (build, sign):
            self.assertIn("if: needs.release-state.outputs.state != 'published'", job)
        self.assertIn("needs: [build, sign, release-state]", release_job)
        gate = next(line.removeprefix("    if: ") for line in release_job.splitlines() if line.startswith("    if: "))
        self.assertTrue(gate.startswith("always() && (") and gate.endswith(")"))
        published, fresh = gate.removeprefix("always() && (").removesuffix(")").split(" || ")
        self.assertTrue(fresh.startswith("(") and fresh.endswith(")"))
        requirements = fresh[1:-1].split(" && ")
        for state, build_result, sign_result, expected in (
            ("missing", "success", "failure", False),
            ("draft", "success", "cancelled", False),
            ("published", "skipped", "skipped", True),
            ("missing", "failure", "skipped", False),
            ("draft", "success", "success", True),
        ):
            with self.subTest(state=state, build=build_result, sign=sign_result):
                conditions = {
                    "needs.release-state.outputs.state == 'published'": state == "published",
                    "needs.build.result == 'success'": build_result == "success",
                    "needs.sign.result == 'success'": sign_result == "success",
                }
                self.assertEqual(conditions[published] or all(conditions[clause] for clause in requirements), expected)

    def test_workflow_packages_mapping_and_checks_packaged_sums_before_publication(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        pack = workflow.split("- name: Verify and package the exact signed APK and mapping", 1)[1].split("      - uses:", 1)[0]
        self.assertIn("--mapping release-unsigned/mapping.txt", pack)
        publish = workflow.split("- name: Publish a draft with verified release assets", 1)[1].split("      - name:", 1)[0]
        self.assertLess(publish.index("sha256sum --check SHA256SUMS"), publish.index("gh release create"))
        self.assertIn('"release/mapping-$TAG.txt"', publish)
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        pending_guard = release_job.index("Reject publication while a release metadata PR is pending")
        live_guard = release_job.index("Revalidate versionCode against current main before publication")
        publish_index = release_job.index("Publish a draft with verified release assets")
        self.assertLess(pending_guard, publish_index)
        self.assertLess(live_guard, publish_index)
        self.assertIn("release_metadata.py validate-live --check-published", release_job)
        self.assertEqual(release_job.count("release_metadata.py pending-metadata-prs"), 2)
        self.assertEqual(release_job.count("validate-live --check-published"), 2)
        self.assertEqual(release_job.count("path: metadata-main\n          persist-credentials: false"), 1)
        publish = release_job[publish_index:release_job.index("Read the published release and its manifest", publish_index)]
        self.assertLess(publish.rindex("validate-live --check-published"), publish.rindex('gh release edit "$TAG"'))
        self.assertLess(publish.rindex("pending-metadata-prs"), publish.rindex('gh release edit "$TAG"'))
        self.assertIn("validate-draft-apks", publish)
        self.assertIn("GIT_CONFIG_KEY_0=\"http.${GITHUB_SERVER_URL}/.extraheader\"", workflow)
        self.assertNotIn("git fetch --no-tags --unshallow origin", workflow)

    @unittest.skipUnless(shutil.which("bash"), "Bash is required for workflow execution")
    def test_publication_requires_a_fresh_remote_tag_peeled_to_the_event_commit(self):
        workflow = (release.ROOT / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        step = workflow.split("      - name: Publish a draft with verified release assets\n", 1)[1].split("      - name:", 1)[0]
        self.assertIn('TAG_COMMIT: ${{ github.sha }}', step)
        self.assertIn('test "$(git rev-parse HEAD)" = "$TAG_COMMIT"', step)
        self.assertIn('--arg tag "$TAG" --arg commit "$TAG_COMMIT" \'.tag == $tag and .commit == $commit\'', step)
        self.assertLess(step.index(".commit == $commit"), step.index('gh release create "$TAG"'))
        self.assertLess(step.rindex('validate-live'), step.index('git_auth fetch'))
        script = textwrap.dedent(step[step.index('          git_auth fetch'):])
        mocks = r'''
            set -euo pipefail
            PATH=/nonexistent TAG=v1.5.2 CHANNEL=stable TAG_COMMIT=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
            git_auth() {
              [[ "$*" == "fetch --quiet --no-tags --depth=1 origin refs/tags/$TAG" && "$scenario" != deleted ]]
            }
            git() {
              [[ "$*" == 'rev-parse --verify FETCH_HEAD^{commit}' && "$scenario" != noncommit ]] || return 1
              if [[ "$scenario" == moved ]]; then echo bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb; else echo "$TAG_COMMIT"; fi
            }
            gh() { echo "$*"; }
        '''
        for scenario in ("deleted", "noncommit", "moved", "same"):
            with self.subTest(scenario=scenario):
                result = subprocess.run(["bash", "--noprofile", "--norc", "-c", textwrap.dedent(mocks) + script],
                                        env={**os.environ, "scenario": scenario, "BASH_ENV": ""},
                                        capture_output=True, text=True, timeout=15)
                self.assertEqual(result.returncode, 0 if scenario == "same" else 1, result.stderr)
                self.assertEqual(bool(result.stdout), scenario == "same")

    def test_metadata_backfill_uses_branch_and_pr_instead_of_direct_main_push(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        branch = workflow.split("      - name: Push metadata update branch", 1)[1].split("      - name: Create or update release metadata PR", 1)[0]
        pr = workflow.split("      - name: Create or update release metadata PR", 1)[1].split("      - name: Close superseded legacy beta metadata PRs", 1)[0]
        self.assertIn("pull-requests: write", release_job)
        self.assertIn("path: metadata-main\n          persist-credentials: false", workflow)
        self.assertIn("git_auth()", branch)
        self.assertIn("BRANCH: ${{ steps.channel.outputs.branch }}", branch)
        self.assertIn("GIT_CONFIG_COUNT=1", branch)
        self.assertIn("unset GH_TOKEN", branch)
        self.assertIn("--force-with-lease=refs/heads/$BRANCH:$remote_oid", branch)
        self.assertIn('HEAD:refs/heads/$BRANCH', branch)
        self.assertNotIn("refs/heads/main", branch)
        self.assertIn("gh pr create", pr)
        self.assertIn("--base main", pr)
        self.assertIn('gh api --paginate --slurp "repos/$GH_REPO/pulls?state=open&per_page=100"', pr)
        self.assertNotIn("git push origin HEAD:refs/heads/main", workflow)
        self.assertNotIn("persist-credentials: true", workflow)

    def run_metadata_step(self, name, scenario, expected, status=0):
        workflow = (release.ROOT / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        step = workflow.split(f"      - name: {name}\n", 1)[1].split("      - name:", 1)[0]
        script = textwrap.dedent(step.split("        run: |\n", 1)[1])
        # Exercise the actual retry loops. No remote or executable is reachable via PATH.
        mocks = r'''
            PATH=/nonexistent
            exec 3>&1
            GH_TOKEN=offline GH_REPO=example/test CHANNEL=beta TAG=v1.5.2-beta.1 BRANCH=release-metadata-beta
            sleep() { :; }
            base64() { read -r ignored || :; echo offline; }
            awk() { while read -r oid rest; do echo "$oid"; done; }
            git() {
              [[ -z ${GH_TOKEN+x} ]] || return 9
              case "$3" in
                rev-parse) if [[ "$4" == HEAD ]]; then echo target; else echo "$(<remote)"; fi ;;
                ls-remote)
                  echo query >&3
                  if [[ "$scenario" == query-error ]]; then return 1; fi
                  if [[ "$scenario" != new ]]; then echo "$(<remote)"; fi ;;
                fetch) if [[ "$scenario" == changed-during-fetch ]]; then echo another > remote; fi ;;
                diff) if [[ "$scenario" == diff-error ]]; then return 128; fi; [[ "$scenario" == same-tree ]] ;;
                push)
                  echo push >&3
                  if [[ "$scenario" == new ]]; then [[ "$4" == "--force-with-lease=refs/heads/$BRANCH:" ]]; return; fi
                  [[ "$4" == "--force-with-lease=refs/heads/$BRANCH:old" ]] || return 9
                  case "$scenario" in
                    timeout) echo target > remote ;;
                    concurrent) echo another > remote ;;
                    transient) [[ -f failed ]] && return 0; : > failed ;;
                  esac
                  return 1 ;;
                *) return 9 ;;
              esac
            }
            echo old > remote
            gh() {
              if [[ "$1" == api ]]; then
                echo list >&3
                if [[ "$scenario" == query-error ]]; then return 1; fi
                echo '{}'
                return 0
              fi
              echo "$2" >&3
              case "$2" in
                create|edit)
                  if [[ "$scenario" != failure ]]; then : > changed; fi
                  return 1 ;;
                *) return 9 ;;
              esac
            }
            jq() {
              if [[ -f changed ]]; then echo current
              elif [[ "$scenario" == edit ]]; then echo existing
              else echo missing; fi
            }
        '''
        with tempfile.TemporaryDirectory() as directory:
            process = subprocess.run(["bash", "--noprofile", "--norc", "-c", textwrap.dedent(mocks) + script],
                                     env={**os.environ, "scenario": scenario, "BASH_ENV": "",
                                          "GITHUB_SERVER_URL": "https://github.com"}, cwd=directory,
                                     capture_output=True, text=True, timeout=15)
        self.assertEqual(process.returncode, status, process.stderr)
        self.assertEqual(process.stdout.split(), expected.split(), process.stderr)

    @unittest.skipUnless(shutil.which("bash"), "Bash is required for workflow execution")
    def test_branch_push_retries_without_overwriting_a_concurrent_change(self):
        for scenario, expected, status in (
            ("new", "query push", 0), ("changed-during-fetch", "query query", 1),
            ("diff-error", "query query query", 1), ("query-error", "query query query", 1),
            ("same-tree", "query", 0), ("timeout", "query push query", 0),
            ("transient", "query push query push", 0), ("concurrent", "query push query", 1),
            ("failure", "query push query push query push", 1),
        ):
            with self.subTest(scenario=scenario):
                self.run_metadata_step("Push metadata update branch", scenario, expected, status)

    @unittest.skipUnless(shutil.which("bash"), "Bash is required for workflow execution")
    def test_pr_retry_rechecks_remote_state_after_create_and_edit(self):
        for scenario, expected, status in (
            ("create", "list create list", 0), ("edit", "list edit list", 0),
            ("query-error", "list list list", 1),
            ("failure", "list create list create list create", 1),
        ):
            with self.subTest(scenario=scenario):
                self.run_metadata_step("Create or update release metadata PR", scenario, expected, status)

    @unittest.skipUnless(shutil.which("bash"), "Bash is required for workflow execution")
    def test_cleanup_rechecks_the_live_beta_and_requires_a_verified_replacement(self):
        workflow = (release.ROOT / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        step = workflow.split("      - name: Close superseded legacy beta metadata PRs\n", 1)[1].split("      - name:", 1)[0]
        script = textwrap.dedent(step.split("        run: |\n", 1)[1])
        # Only the isolated shell functions below can receive GitHub calls.
        mocks = r'''
            PATH=/nonexistent RUNNER_TEMP=. GH_REPO=example/test TAG=v1.5.2-beta.1
            sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
            gh() {
              case "$1 $2" in
                'pr close') echo "$3" >> closed ;;
                'api repos/example/test/contents/'*)
                  [[ "$2" == *'?ref=main' || "$2" == *"?ref=$sha" ]] || return 1
                  echo '{}' ;;
                'api '*) if [[ "$scenario" == outage ]]; then return 1; fi; echo '{}' ;;
                *) return 9 ;;
              esac
            }
            env() {
              case "$5" in
                highest) if [[ "$scenario" == stale ]]; then echo v1.5.2-beta.2; else echo "$TAG"; fi ;;
                legacy-beta-metadata-prs) read -r ignored; if [[ "$scenario" != empty ]]; then echo 21; echo 42; fi ;;
                verify-beta-replacement)
                  [[ "$1 $2" == '-u GH_TOKEN' && "${11}" == metadata-main/version/beta.json ]] || return 9
                  [[ "$scenario" == merged || ( "$scenario" != wrong-content && "${13}" == ./replacement-beta.json ) ]] ;;
                *) return 9 ;;
              esac
            }
            jq() {
              read -r ignored
              if [[ "$2" == .content ]]; then echo metadata; return; fi
              [[ "${!#}" == *'.head.sha'* ]] || return 9
              case "$scenario" in
                no-replacement) return 1 ;;
                malformed-head) echo short ;;
                moved-head) if [[ -e replacement-beta.json ]]; then echo aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa; else echo "$sha"; fi ;;
                closed) [[ ! -e replacement-beta.json ]] && echo "$sha" ;;
                *) echo "$sha" ;;
              esac
            }
            base64() { read -r ignored || :; echo metadata; }
        '''
        for scenario, status, expected in (("stale", 0, []), ("empty", 0, []), ("outage", 1, []),
                                           ("no-replacement", 1, []), ("wrong-content", 1, []),
                                           ("malformed-head", 1, []), ("moved-head", 1, []), ("closed", 1, []),
                                           ("merged", 0, ["21", "42"]), ("replacement", 0, ["21", "42"])):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as directory:
                result = subprocess.run(["bash", "--noprofile", "--norc", "-c", textwrap.dedent(mocks) + script],
                                        env={**os.environ, "scenario": scenario, "BASH_ENV": ""}, cwd=directory,
                                        capture_output=True, text=True, timeout=15)
                self.assertEqual(result.returncode, status, result.stderr)
                closed = Path(directory) / "closed"
                self.assertEqual(closed.read_text(encoding="utf-8").splitlines() if closed.exists() else [], expected)

    def test_beta_replacement_requires_complete_verified_metadata_including_merged_logs(self):
        tag = "v1.5.2-beta.1"
        published = dict(versionName=tag[1:], versionCode=153, changelog=tag, fileSize=1_200_000,
                         sha256="c" * 64, downloadUrl=release.download_url(tag),
                         versionLogs=[dict(name=tag[1:], code=153, desc="Beta")])
        expected = dict(published, versionLogs=published["versionLogs"] + [dict(name="1.5.1", code=152, desc="Live")])
        release.verify_beta_replacement(tag, published, expected, dict(expected))
        incomplete = {key: value for key, value in published.items() if key not in ("versionLogs", "changelog")}
        for candidate in (incomplete, published, dict(expected, changelog=tag + "\nChanged"),
                          dict(expected, versionLogs=[]), dict(expected, versionCode=153.0)):
            with self.subTest(candidate=candidate), self.assertRaises(ValueError):
                release.verify_beta_replacement(tag, published, expected, candidate)
        stale = dict(expected, sha256="d" * 64)
        with self.assertRaisesRegex(ValueError, "does not identify the published APK"):
            release.verify_beta_replacement(tag, published, stale, stale)


    def test_metadata_backfill_is_separate_from_ephemeral_branch_push_and_pr(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        backfill = workflow.split("      - name: Backfill only matching main channel metadata", 1)[1].split("      - name: Re-evaluate the published channel candidate before PR mutation", 1)[0]
        branch = workflow.split("      - name: Push metadata update branch", 1)[1].split("      - name: Create or update release metadata PR", 1)[0]
        pr = workflow.split("      - name: Create or update release metadata PR", 1)[1].split("      - name: Close superseded legacy beta metadata PRs", 1)[0]
        self.assertIn("python3 scripts/release_metadata.py backfill", backfill)
        self.assertNotIn("GH_TOKEN:", backfill)
        self.assertNotIn("python3 scripts/release_metadata.py", branch + pr)
        self.assertIn("if: steps.backfill.outputs.changed == 'true' && steps.metadata-candidate.outputs.eligible == 'true'", branch)
        self.assertIn("if: steps.backfill.outputs.changed == 'true' && steps.metadata-candidate.outputs.eligible == 'true'", pr)
        self.assertLess(branch.index("unset GH_TOKEN"), branch.index("git_auth()"))
        self.assertIn("GH_TOKEN: " + "$" + "{{ github.token }}", pr)
        self.assertNotIn("[skip ci]", workflow)
        self.assertNotIn('owner="${GH_REPO%%/*}"', pr)
        self.assertIn('gh pr create --repo "$GH_REPO" --base main --head "$BRANCH"', pr)
        self.assertIn('gh api --paginate --slurp "repos/$GH_REPO/pulls?state=open&per_page=100"', pr)
        self.assertIn('.head.repo.full_name == $repo', pr)
        self.assertIn('.base.repo.full_name == $repo', pr)
        self.assertIn('elif .[0].title == $title and .[0].body == $body then "current"', pr)
        self.assertNotIn('gh pr create --repo "$GH_REPO" --base main --head "$owner:$BRANCH"', pr)

    def test_published_tag_rerun_skips_new_candidate_gates_and_still_backfills(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        for name in ("Reject publication while a release metadata PR is pending",
                     "Revalidate versionCode against current main before publication"):
            step = release_job.split(f"- name: {name}\n", 1)[1].split("      - name:", 1)[0]
            self.assertIn("if: steps.release-state.outputs.state != 'published'", step)
        backfill = release_job.split("- name: Backfill only matching main channel metadata\n", 1)[1].split("      - name:", 1)[0]
        self.assertNotIn("if:", backfill)
        self.assertIn("needs.release-state.outputs.state == 'published'", release_job)


    def test_tag_classification_and_highest_published_release_share_the_grammar(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        self.assertIn('channel=$(python3 scripts/release_metadata.py channel --tag "$TAG")', workflow)
        self.assertIn('if [[ "$CHANNEL" == beta ]]; then', workflow)
        self.assertNotIn('*-beta*', workflow)
        self.assertEqual(release.release_channel("v1.5.2"), "stable")
        for suffix in ("beta", "BETA.1", "beta-1", "beta1", "beta.1.test-2"):
            with self.subTest(suffix=suffix):
                tag = f"v1.5.2-{suffix}"
                self.assertEqual(release.release_channel(tag), "beta")
                pages = [[dict(tag_name=tag, draft=False, prerelease=True)]]
                self.assertEqual(release.highest_published_tag(pages, "beta"), tag)
        for tag in ("1.5.2", "v1.05.2", "v1.5.2-beta.", "v1.5.2-beta.01", "v1.5.2-betamax",
                    "v1.5.2-rc1", "v1.5.2-dev-beta.2", "v1.5.2-beta.1/other", "v1.5.2-beta.1\n"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.release_channel(tag)

    def test_beta_metadata_pr_rechecks_highest_live_release_before_mutation(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        gate = workflow.split("      - name: Re-evaluate the published channel candidate before PR mutation", 1)[1].split("      - name: Push metadata update branch", 1)[0]
        push = workflow.split("      - name: Push metadata update branch", 1)[1].split("      - name: Create or update release metadata PR", 1)[0]
        pr = workflow.split("      - name: Create or update release metadata PR", 1)[1].split("      - name: Close superseded legacy beta metadata PRs", 1)[0]
        cleanup = workflow.split("      - name: Close superseded legacy beta metadata PRs", 1)[1].split("      - name: Reconcile latest after release transaction", 1)[0]
        self.assertIn("group: release-latest-pointer-${{ github.repository }}", release_job)
        self.assertIn("queue: max", release_job)
        self.assertIn('gh api --paginate --slurp "repos/$GH_REPO/releases?per_page=100"', gate)
        self.assertIn('env -u GH_TOKEN python3 scripts/release_metadata.py highest --channel "$CHANNEL"', gate)
        self.assertIn('if [[ "$TAG" != "$highest" ]]', gate)
        self.assertNotIn("gh pr close", gate)
        self.assertLess(workflow.index("      - name: Create or update release metadata PR"), workflow.index("      - name: Close superseded legacy beta metadata PRs"))
        self.assertIn("steps.metadata-candidate.outputs.eligible == 'true'", cleanup)
        self.assertNotIn("steps.backfill.outputs.changed", cleanup)
        self.assertIn('contents/version/beta.json?ref=$ref', cleanup)
        self.assertIn('metadata_matches_latest "$replacement_metadata"', cleanup)
        self.assertIn('python3 scripts/release_metadata.py legacy-beta-metadata-prs --repo "$GH_REPO"', cleanup)
        self.assertIn('gh api --paginate --slurp "repos/$GH_REPO/releases?per_page=100" > "$release_pages"', cleanup)
        self.assertIn('if [[ "$TAG" != "$highest_beta" ]]', cleanup)
        self.assertIn('--releases "$release_pages"', cleanup)
        self.assertNotIn("startswith(\"release-metadata-v\")", cleanup)
        self.assertIn("BRANCH: ${{ steps.channel.outputs.branch }}", push)
        self.assertIn("gh pr edit", pr)
        self.assertIn("gh pr create", pr)
        self.assertNotIn("release-metadata-${{ github.ref_name }}", workflow)
        notes = (release.ROOT / "docs/releasing.md").read_text(encoding="utf-8")
        self.assertIn("highest currently published beta", notes)
        self.assertIn("can be merged after a newer beta is published but before", notes)
        self.assertIn("required PR status checks are not claimed to have run", notes)

    def test_highest_published_tag_skips_drafts_misclassified_and_stale_releases(self):
        pages = [[dict(tag_name="v1.8.0-beta.2", draft=False, prerelease=True),
                  dict(tag_name="v1.10.0", draft=False, prerelease=False),
                  dict(tag_name="v9.0.0-beta.1", draft=False, prerelease=False),
                  dict(tag_name="v9.0.0", draft=False, prerelease=True)],
                 [dict(tag_name="v1.8.0-BETA-10", draft=False, prerelease=True),
                  dict(tag_name="v1.8.0-beta9", draft=False, prerelease=True),
                  dict(tag_name="v1.9.1", draft=False, prerelease=False),
                  dict(tag_name="v2.0.0-beta", draft=True, prerelease=True),
                  dict(tag_name="v2.0.0-rc", draft=False, prerelease=True)]]
        for order in (pages, pages[::-1]):
            self.assertEqual(release.highest_published_tag(order, "beta"), "v1.8.0-BETA-10")
            self.assertEqual(release.highest_published_tag(order, "stable"), "v1.10.0")
        with self.assertRaises(ValueError):
            release.highest_published_tag([[]], "beta")

    def test_latest_reconciliation_runs_even_if_release_job_fails(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        reconcile = workflow[workflow.index("  reconcile-latest:"):]
        group = "release-latest-pointer-" + "$" + "{{ github.repository }}"
        for block in (release_job, reconcile):
            self.assertIn(f"group: {group}", block)
            self.assertIn("cancel-in-progress: false", block)
            self.assertIn("queue: max", block)
            self.assertIn('formal_tags=$(gh api --paginate --slurp "repos/$GH_REPO/releases?per_page=100"', block)
            self.assertIn("sort -V", block)
            self.assertIn('gh release edit "$highest" --latest', block)
            self.assertIn("reconcile_once() {", block)
            self.assertIn("for attempt in 1 2 3; do", block)
            self.assertIn('sleep "$attempt"', block)
            self.assertIn("|| return 1", block)
        self.assertIn("if: always()", release_job)
        self.assertIn("needs: release", reconcile)
        self.assertIn("if: always()", reconcile)
        self.assertIn("select(.draft == false and .prerelease == false)", reconcile)
        self.assertIn('gh release create "$TAG" --verify-tag --draft --latest=false', release_job)
        self.assertIn('gh release edit "$TAG" --draft=false --prerelease --latest=false', release_job)
        self.assertIn('gh release edit "$TAG" --draft=false --prerelease=false --latest=false', release_job)
        self.assertEqual(workflow.count('gh release edit "$highest" --latest'), 2)


    def test_reconciliation_repairs_pointer_after_release_failure_cancel_or_api_error(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        release_job = workflow[workflow.index("  release:\n"):workflow.index("  reconcile-latest:\n")]
        fallback = workflow[workflow.index("  reconcile-latest:"):]
        self.assertIn("- name: Reconcile latest after release transaction\n        if: always()", release_job)
        self.assertIn("needs: release", fallback)
        self.assertIn("if: always()", fallback)
        self.assertIn("cancel-in-progress: false", fallback)
        self.assertIn("queue: max", fallback)
        rank = lambda tag: tuple(map(int, tag[1:].split(".")))
        def publish(tag, live, pointer):
            live.append(tag)  # Publication passes --latest=false and does not mutate the pointer.
            return pointer
        def reconcile(live, pointer, responses):
            for response in responses:
                if response == "success":
                    return max(live, key=rank)
                if response == "cancelled":
                    return pointer
            return pointer
        for outcome in ("failed", "cancelled"):
            live = ["v1.5.9"]
            pointer = "v1.5.9"
            pointer = publish("v1.7.0", live, pointer)
            if outcome == "cancelled":
                pointer = reconcile(live, pointer, ["cancelled"])
            else:
                pointer = reconcile(live, pointer, ["api-failure"] * 3)
            self.assertNotEqual(pointer, max(live, key=rank))
            # The queued fallback takes the same lock and repairs the pointer after a transient API failure.
            pointer = reconcile(live, pointer, ["api-failure", "success"])
            self.assertEqual(pointer, max(live, key=rank))


    def test_apk_branch_runs_do_not_cancel_pull_request_validation(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Apk.yml").read_text(encoding="utf-8")
        self.assertIn("group: build-${{ github.workflow }}-${{ github.repository }}-${{ github.event.pull_request.head.repo.full_name || github.repository }}-${{ github.event.pull_request.head.ref || github.ref_name }}", workflow)
        self.assertNotIn("github.event.pull_request.number", workflow)
        self.assertIn("github.event.pull_request.head.repo.full_name || github.repository", workflow)
        self.assertIn("github.event.pull_request.head.ref || github.ref_name", workflow)
        self.assertIn("cancel-in-progress: true", workflow)
        key = lambda base, head_repo, head_branch: (base, head_repo, head_branch)
        self.assertEqual(key("owner/repo", "owner/repo", "topic"), key("owner/repo", "owner/repo", "topic"))
        self.assertNotEqual(key("owner/repo", "fork-a/repo", "topic"), key("owner/repo", "fork-b/repo", "topic"))

    def test_draft_asset_repair_is_guarded_and_latest_is_highest_only(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        repair = workflow.index('if [[ "$state" == invalid ]]; then')
        delete = workflow.index("gh api --method DELETE", repair)
        self.assertLess(workflow.index("require_draft", repair), delete)
        self.assertEqual(workflow[workflow.rfind("require_draft", repair, delete):delete].count("require_draft"), 1)
        formal = f"^v{release.NUMBER}([.]{release.NUMBER}){{2}}$"
        self.assertIn(f"FORMAL_TAG_PATTERN: '{formal}'", workflow)
        self.assertEqual(workflow.count('--arg pattern "$FORMAL_TAG_PATTERN"'), 2)
        self.assertEqual(workflow.count('select(test($pattern))'), 2)
        self.assertIn('gh release edit "$highest" --latest', workflow)
        self.assertEqual(workflow.count('gh release edit "$highest" --latest'), 2)
        self.assertIn("--latest=false", workflow)
        self.assertNotIn('gh release edit "$TAG" --draft=false --latest\n', workflow)
        self.assertIn("group: release-${{ github.ref }}", workflow)
        reconcile = workflow[workflow.index("  reconcile-latest:"):]
        self.assertIn("needs: release", reconcile)
        self.assertIn("group: release-latest-pointer-${{ github.repository }}", reconcile)
        self.assertIn("cancel-in-progress: false", reconcile)
        self.assertIn("queue: max", reconcile)
        self.assertIn("Set latest to the highest published formal release", reconcile)

    def test_serialized_reconciliation_survives_out_of_order_completion(self):
        rank = lambda tag: tuple(map(int, tag[1:].split(".")))
        def publish(tag, live, pointer):
            live.append(tag)  # --latest=false: publishing changes the live set, never the pointer.
            return pointer
        def reconcile(live, pointer):
            formal = [tag for tag in live if "-beta" not in tag]
            return max(formal, key=rank) if formal else pointer
        for publish_before_reconcile in (False, True):
            live = ["v1.5.9"]
            pointer = "v1.5.9"
            if publish_before_reconcile:
                pointer = publish("v1.7.0", live, pointer)
                self.assertEqual(pointer, "v1.5.9")
                # A queued stale reconcile acquires the shared lock later and reads the new live release.
                pointer = reconcile(live, pointer)
                pointer = reconcile(live, pointer)
            else:
                pointer = reconcile(live, pointer)  # Older reconciliation owns the lock before publish.
                pointer = publish("v1.7.0", live, pointer)  # New publish waits and cannot auto-mark latest.
                self.assertEqual(pointer, "v1.5.9")
                pointer = reconcile(live, pointer)
            self.assertEqual(pointer, "v1.7.0")
        for publish_order in (("v1.6.0", "v1.7.0"), ("v1.7.0", "v1.6.0")):
            live = ["v1.5.9"]
            pointer = "v1.5.9"
            for tag in publish_order:
                old_pointer = pointer
                pointer = publish(tag, live, pointer)
                self.assertEqual(pointer, old_pointer)
                pointer = reconcile(live, pointer)
            self.assertEqual(pointer, "v1.7.0")
        live = ["v1.5.9"]
        pointer = publish("v1.8.0-beta.1", live, "v1.5.9")
        self.assertEqual(reconcile(live, pointer), "v1.5.9")


    def test_channel_promotion_runs_after_published_release_verification(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        publish = workflow.index("      - name: Publish a draft with verified release assets")
        read_published = workflow.index("      - name: Read the published release and its manifest")
        backfill = workflow.index("      - name: Backfill only matching main channel metadata")
        self.assertLess(publish, read_published)
        self.assertLess(read_published, backfill)
        self.assertIn('gh release download "$TAG" --pattern "$CHANNEL.json"', workflow[read_published:backfill])
        self.assertIn('--channel-metadata "$RUNNER_TEMP/$CHANNEL.json"', workflow[backfill:])
        self.assertIn('git -C metadata-main add -- "version/$CHANNEL.json"', workflow[backfill:])
        self.assertIn('validate --tag "$TAG" --require-unpromoted', workflow)


    def test_signing_separation_and_strict_build_are_required(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/Build-Release.yml").read_text(encoding="utf-8")
        build = workflow.split("  build:", 1)[1].split("  sign:", 1)[0]
        sign = workflow.split("  sign:", 1)[1].split("  release:", 1)[0]
        secrets = ("GKD_STORE_FILE_BASE64", "GKD_STORE_PASSWORD", "GKD_KEY_ALIAS", "GKD_KEY_PASSWORD")
        for secret in secrets:
            self.assertNotIn(secret, build)
            self.assertIn(secret, sign)
        self.assertIn("apksigner", sign)
        self.assertIn("release_metadata.py package", sign)
        self.assertNotIn("./gradlew", sign)
        self.assertNotIn("gradle/actions/", sign)
        self.assertTrue((release.ROOT / "gradle/verification-metadata.xml").is_file())
        self.assertIn("--dependency-verification=strict gkd-app:assembleGkdRelease", build)
        self.assertIn("--dependency-verification=strict gkd-app:assembleGkdPerf", build)
        self.assertIn("environment: android-release", sign)
        notes = (release.ROOT / "docs/releasing.md").read_text(encoding="utf-8")
        self.assertIn("gradle/verification-metadata.xml", notes)
        self.assertIn("--dependency-verification=strict verifyReleaseDependencyVersions", notes)
        self.assertIn("Local checks do not verify the published APK", notes)

class ReleaseMetadataTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.git_commit = None
        (self.root / "gkd-app").mkdir()
        (self.root / "version").mkdir()
        (self.root / "gkd-app/build.gradle.kts").write_text('versionCode = 153; versionName = "1.5.2"', encoding="utf-8")
        (self.root / "CHANGELOG.md").write_text("## v1.5.2（2026-11-16）\nRelease\n\n## v1.5.1（2026-11-12）\nPrevious\n", encoding="utf-8")
        data = dict(versionCode=152, versionName="1.5.1", changelog="v1.5.1\nPrevious", fileSize=1_200_000,
                    sha256="c" * 64, downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.1/GKD-XA-v1.5.1.apk",
                    versionLogs=[dict(code=152, name="1.5.1", desc="Previous")])
        beta = dict(versionCode=152, versionName="1.5.1-beta.1", changelog="v1.5.1-beta.1\nPrevious beta", fileSize=0,
                    downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.1-beta.1/GKD-XA-v1.5.1-beta.1.apk",
                    versionLogs=[dict(code=152, name="1.5.1-beta.1", desc="Previous beta")])
        release.save(self.root / "version/stable.json", data)
        release.save(self.root / "version/beta.json", beta)
        self.apk = self.root / "input.apk"
        self.map_id = "a" * 64
        marker = f'~~R8{{"pg-map-id":"{self.map_id}"}}'.encode("ascii")
        with zipfile.ZipFile(self.apk, "w") as apk:
            apk.writestr("classes.dex", b"dex\0" + marker + b"\0" * 1_000_001)
        self.mapping = self.root / "input-mapping.txt"
        self.mapping_header = (
            b"# compiler: R8\n# compiler_version: 9.5.28\n# min_api: 26\n# common_typos_disable\n"
            b'# {"id":"com.android.tools.r8.mapping","version":"2.2"}\n'
            + f"# pg_map_id: {self.map_id}\n".encode("ascii")
        )
        self.mapping_body = b'original.Class -> a:\n# {"id":"sourceFile","fileName":"Class.kt"}\n    int index -> b\n'
        self.mapping.write_bytes(self.mapping_header + self.mapping_hash_line(self.mapping_body) + self.mapping_body)
        self.args = argparse.Namespace(tag="v1.5.2", apk=self.apk, mapping=self.mapping,
                                      output_dir=self.root / "release", aapt2=None)
        self.badging = "package: name='li.songe.gkdx' versionCode='153' versionName='1.5.2'"
        self.signers = [release.RELEASE_SIGNER_SHA256]

    @staticmethod
    def mapping_hash_line(body):
        return f"# pg_map_hash: SHA-256 {hashlib.sha256(body).hexdigest()}\n".encode("ascii")


    def pack(self):
        def output(command, **kwargs):
            if command[0] == "aapt2":
                return self.badging
            if command[0] == "apksigner":
                return "\n".join(f"Signer #{index + 1} certificate SHA-256 digest: {digest}" for index, digest in enumerate(self.signers))
            if command == ["git", "rev-parse", "HEAD"]:
                return self.git_commit or "a" * 40
            self.fail(f"Unexpected external tool: {command[0]}")
        with patch.object(release, "ROOT", self.root), patch.object(release, "sdk_tool", side_effect=lambda name, explicit=None: name), patch.object(release.subprocess, "check_output", side_effect=output):
            release.package(self.args)


    def test_changelog_section_parser_accepts_and_rejects_consistent_headers(self):
        for heading in ("## v1.5.2（2026-11-16）", "## v1.5.2 (release)", "## v1.5.2"):
            with self.subTest(heading=heading):
                self.assertTrue(release.changelog_section(heading + "\nNotes", "v1.5.2"))
        self.assertIsNone(release.changelog_section("## v1.5.20（later）\nNotes", "v1.5.2"))

    def test_packages_exact_bytes_identity_and_certificate(self):
        self.pack()
        out = self.args.output_dir
        manifest = release.load(out / "release-manifest.json")
        digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        self.assertEqual(manifest["sha256"], digest)
        self.assertEqual(manifest["fileSize"], self.apk.stat().st_size)
        self.assertEqual(manifest["signerSha256"], release.RELEASE_SIGNER_SHA256)
        self.assertEqual((out / manifest["asset"]).read_bytes(), self.apk.read_bytes())
        mapping = manifest["mapping"]
        mapping_digest = hashlib.sha256(self.mapping.read_bytes()).hexdigest()
        self.assertEqual(mapping, dict(asset="mapping-v1.5.2.txt", fileSize=self.mapping.stat().st_size,
                                       sha256=mapping_digest, r8MapId=self.map_id))
        self.assertEqual((out / mapping["asset"]).read_bytes(), self.mapping.read_bytes())
        sums = f'{digest}  {manifest["asset"]}\n{mapping_digest}  {mapping["asset"]}\n'
        self.assertEqual((out / "SHA256SUMS").read_bytes(), sums.encode("ascii"))
        for name in ("stable.json", "beta.json", "release-manifest.json", "RELEASE_NOTES.md"):
            self.assertNotIn(b"\r", (out / name).read_bytes(), name)
        for channel in ("stable", "beta"):
            data = release.load(out / f"{channel}.json")
            if channel == "stable":
                self.assertEqual((data["fileSize"], data["sha256"]), (manifest["fileSize"], digest))
            else:
                self.assertEqual(data, release.load(self.root / "version/beta.json"))
        self.assertNotIn("Previous", (out / "RELEASE_NOTES.md").read_text(encoding="utf-8"))

    def configure_beta_release(self):
        tag = "v1.5.2-beta.1"
        (self.root / "gkd-app/build.gradle.kts").write_text('versionCode = 153; versionName = "1.5.2-beta.1"', encoding="utf-8")
        changelog = self.root / "CHANGELOG.md"
        previous = changelog.read_text(encoding="utf-8")
        changelog.write_text("## v1.5.2-beta.1（2026-11-17）\nBeta release\n\n" + previous, encoding="utf-8")
        self.args.tag = tag
        self.badging = "package: name='li.songe.gkdx' versionCode='153' versionName='1.5.2-beta.1'"
        return tag


    def test_beta_package_ignores_stable_identity_and_preserves_stable_metadata(self):
        self.configure_beta_release()
        beta_path = self.root / "version/beta.json"
        stable_path = self.root / "version/stable.json"
        beta_before = beta_path.read_bytes()
        stable_before = stable_path.read_bytes()
        self.pack()
        out = self.args.output_dir
        self.assertEqual((out / "stable.json").read_bytes(), stable_before)
        self.assertEqual(beta_path.read_bytes(), beta_before)
        beta_out = release.load(out / "beta.json")
        manifest = release.load(out / "release-manifest.json")
        self.assertEqual((beta_out["versionCode"], beta_out["versionName"]), (153, "1.5.2-beta.1"))
        self.assertEqual(beta_out["downloadUrl"], "https://github.com/84593320z/GKD-XA/releases/download/v1.5.2-beta.1/GKD-XA-v1.5.2-beta.1.apk")
        self.assertEqual(beta_out["changelog"], "v1.5.2-beta.1\nBeta release")
        self.assertEqual(beta_out["versionLogs"][0], dict(code=153, name="1.5.2-beta.1", desc="Beta release"))
        self.assertEqual((beta_out["fileSize"], beta_out["sha256"]), (manifest["fileSize"], manifest["sha256"]))
        self.assertNotEqual(beta_out, release.load(beta_path))

    def test_candidates_must_stay_outside_live_files_before_publication(self):
        for channel in ("stable", "beta"):
            with self.subTest(channel=channel):
                tag = self.configure_beta_release() if channel == "beta" else self.args.tag
                live = self.root / f"version/{channel}.json"
                before = live.read_bytes()
                candidate = release.channel_metadata(self.root, 153, tag[1:], tag)
                self.assertEqual(candidate["fileSize"], 0)
                self.assertNotIn("sha256", candidate)
                self.assertEqual(release.validate(self.root, tag, require_unpromoted=True), (153, tag[1:]))
                try:
                    release.save(live, candidate)
                    # Ordinary development/metadata PR validation also runs after promotion.
                    self.assertEqual(release.validate(self.root), (153, tag[1:]))
                    with self.assertRaisesRegex(ValueError, f"must stay outside version/{channel}.json"):
                        release.validate(self.root, tag, require_unpromoted=True)
                    with self.assertRaises(ValueError):
                        self.pack()
                finally:
                    live.write_bytes(before)

    def test_live_validation_requires_upgradeable_codes_across_both_channels(self):
        live = self.root / "live"
        (live / "version").mkdir(parents=True)
        for channel in ("stable", "beta"):
            shutil.copyfile(self.root / f"version/{channel}.json", live / f"version/{channel}.json")

        self.assertEqual(release.validate_live_release(self.root, "v1.5.2", live), (153, "1.5.2"))

        beta = release.load(live / "version/beta.json")
        beta.update(versionCode=153, versionName="1.5.2-beta.1", versionLogs=[
            dict(code=153, name="1.5.2-beta.1", desc="Live beta"), *beta["versionLogs"]
        ])
        release.save(live / "version/beta.json", beta)
        with self.assertRaisesRegex(ValueError, "exceed the latest beta release"):
            release.validate_live_release(self.root, "v1.5.2", live)

        release.save(live / "version/beta.json", release.load(self.root / "version/beta.json"))
        stable = release.load(live / "version/stable.json")
        stable.update(versionCode=153, versionName="1.5.2", changelog="v1.5.2\nRelease",
                      downloadUrl=release.download_url("v1.5.2"),
                      versionLogs=[dict(code=153, name="1.5.2", desc="Release"), *stable["versionLogs"]])
        release.save(live / "version/stable.json", stable)
        with self.assertRaisesRegex(ValueError, "exceed the live stable channel"):
            release.validate_live_release(self.root, "v1.5.2", live)

    def audit_published(self, released_tag, code, *, candidate="v1.5.2", manifest_fields=None,
                        apk_fields=None, asset_fields=None, channel_fields=None,
                        channel_asset_fields=None, mapping_fields=None, mapping_asset_fields=None,
                        legacy_channel=None, legacy_manifest=False, omit_assets=(), duplicate_assets=(),
                        download_overrides=None, extra_assets=()):
        channel = release.release_channel(released_tag)
        apk_name = f"GKD-XA-{released_tag}.apk"
        apk_size, apk_digest = 1_200_000, "c" * 64
        mapping_name = f"mapping-{released_tag}.txt"
        mapping_payload = self.mapping.read_bytes()
        mapping_digest = hashlib.sha256(mapping_payload).hexdigest()
        mapping_data = dict(asset=mapping_name, fileSize=len(mapping_payload),
                            sha256=mapping_digest, r8MapId=self.map_id)
        mapping_data.update(mapping_fields or {})
        manifest = dict(tag=released_tag, versionCode=code, versionName=released_tag[1:],
                        package=release.RELEASE_PACKAGE, signerSha256=release.RELEASE_SIGNER_SHA256,
                        asset=apk_name, fileSize=apk_size, sha256=apk_digest, mapping=mapping_data)
        if legacy_manifest:
            del manifest["mapping"]
        manifest.update(manifest_fields or {})
        asset_name = "release-manifest.json" if legacy_channel is None else f"{channel}.json"
        payload = json.dumps(manifest if legacy_channel is None else legacy_channel).encode("utf-8")
        metadata = dict(name=asset_name, state="uploaded", size=len(payload),
                        digest=f"sha256:{hashlib.sha256(payload).hexdigest()}")
        metadata.update(asset_fields or {})
        apk = dict(name=apk_name, state="uploaded", size=apk_size, digest=f"sha256:{apk_digest}")
        apk.update(apk_fields or {})
        channel_data = legacy_channel or dict(
            versionCode=code, versionName=released_tag[1:], changelog=f"{released_tag}\nPublished",
            fileSize=apk_size, sha256=apk_digest, downloadUrl=release.download_url(released_tag),
            versionLogs=[dict(code=code, name=released_tag[1:], desc="Published")],
        )
        channel_data = dict(channel_data, **(channel_fields or {}))
        channel_payload = json.dumps(channel_data).encode("utf-8")
        channel_asset_name = f"{channel}.json"
        channel_asset = dict(name=channel_asset_name, state="uploaded", size=len(channel_payload),
                             digest=f"sha256:{hashlib.sha256(channel_payload).hexdigest()}")
        channel_asset.update(channel_asset_fields or {})
        mapping_asset = dict(name=mapping_name, state="uploaded", size=len(mapping_payload),
                             digest=f"sha256:{mapping_digest}")
        mapping_asset.update(mapping_asset_fields or {})
        assets = [metadata, apk]
        if asset_name != channel_asset_name:
            assets.append(channel_asset)
        payloads = {asset_name: payload, apk_name: b"test apk", channel_asset_name: channel_payload}
        if legacy_channel is None and not legacy_manifest:
            assets.append(mapping_asset)
            payloads[mapping_name] = mapping_payload
        for name in omit_assets:
            assets = [item for item in assets if item["name"] != name]
        for name in duplicate_assets:
            existing = next(item for item in assets if item["name"] == name)
            assets.append(dict(existing))
        assets.extend(extra_assets)
        download_overrides = download_overrides or {}
        pages = [[dict(tag_name=candidate, draft=True, prerelease=False)],
                 [dict(tag_name=released_tag, draft=False, prerelease=channel == "beta", assets=assets)]]

        def download(args, **kwargs):
            self.assertEqual(args[:3], ["gh", "release", "download"])
            self.assertEqual(args[3], released_tag)
            requested_name = args[args.index("--pattern") + 1]
            self.assertIn(requested_name, payloads)
            target = Path(args[args.index("--dir") + 1]) / requested_name
            target.write_bytes(download_overrides.get(requested_name, payloads[requested_name]))
            return subprocess.CompletedProcess(args, 0, "", "")

        with patch.object(release.subprocess, "check_output", return_value=json.dumps(pages)) as query, \
                patch.object(release.subprocess, "run", side_effect=download):
            result = release.validate_live_release(self.root, candidate, self.root, check_published=True,
                                                   repository="example/repo")
            self.assertIn("--paginate", query.call_args.args[0])
            self.assertIn("--slurp", query.call_args.args[0])
            return result

    def test_live_validation_rejects_code_used_by_an_unbackfilled_cross_channel_release(self):
        with self.assertRaisesRegex(ValueError, "exceed every published"):
            self.audit_published("v1.5.2-beta.1", 153)

    def test_live_validation_rejects_code_used_by_an_unbackfilled_same_channel_release(self):
        (self.root / "gkd-app/build.gradle.kts").write_text(
            'versionCode = 153; versionName = "1.5.10"', encoding="utf-8")
        (self.root / "CHANGELOG.md").write_text(
            "## v1.5.10（2026-11-18）\nNew release\n\n" +
            (self.root / "CHANGELOG.md").read_text(encoding="utf-8"), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "exceed every published"):
            self.audit_published("v1.5.7", 153, candidate="v1.5.10")

    def test_published_manifest_must_agree_with_main_even_for_known_tags(self):
        self.assertEqual(self.audit_published("v1.5.1", 152), (153, "1.5.2"))
        with self.assertRaisesRegex(ValueError, "disagrees with the live stable log"):
            self.audit_published("v1.5.1", 151)
        for changes in (dict(fileSize=1_234_567), dict(sha256="a" * 64)):
            path = self.root / "version/stable.json"
            original = release.load(path)
            release.save(path, dict(original, **changes))
            with self.subTest(changes=changes), self.assertRaisesRegex(ValueError, "disagrees with live stable"):
                self.audit_published("v1.5.1", 152)
            release.save(path, original)

    def test_published_manifest_and_download_must_match_the_apk(self):
        for changes, message in (
                (dict(manifest_fields=dict(tag="v1.5.0")), "manifest identity differs"),
                (dict(manifest_fields=dict(package="example.app")), "manifest identity differs"),
                (dict(manifest_fields=dict(signerSha256="b" * 64)), "manifest identity differs"),
                (dict(manifest_fields=dict(asset="other.apk")), "manifest APK identity differs"),
                (dict(manifest_fields=dict(fileSize=1_200_001)), "APK does not match"),
                (dict(apk_fields=dict(size=1_200_001)), "APK does not match"),
                (dict(apk_fields=dict(digest="sha256:" + "a" * 64)), "APK does not match"),
                (dict(apk_fields=dict(state="starter")), "APK does not match"),
                (dict(asset_fields=dict(size=1)), "metadata size differs"),
                (dict(asset_fields=dict(digest="sha256:" + "b" * 64)), "metadata digest differs")):
            with self.subTest(changes=changes), self.assertRaisesRegex(ValueError, message):
                self.audit_published("v1.5.1", 152, **changes)

    def test_modern_manifest_requires_matching_channel_and_mapping_assets(self):
        cases = (
            (dict(asset_fields={"digest": None}), "release-manifest.json asset has no valid SHA-256 digest"),
            (dict(asset_fields={"digest": "sha256:abc"}), "release-manifest.json asset has no valid SHA-256 digest"),
            (dict(channel_asset_fields={"digest": None}), "stable.json asset has no valid SHA-256 digest"),
            (dict(mapping_asset_fields={"digest": None}), "Published mapping does not match"),
            (dict(omit_assets=("stable.json",)), "no unique uploaded stable.json asset"),
            (dict(duplicate_assets=("stable.json",)), "no unique uploaded stable.json asset"),
            (dict(omit_assets=("mapping-v1.5.1.txt",)), "no unique uploaded mapping-v1.5.1.txt asset"),
            (dict(duplicate_assets=("mapping-v1.5.1.txt",)), "no unique uploaded mapping-v1.5.1.txt asset"),
            (dict(mapping_asset_fields={"digest": "sha256:" + "b" * 64}),
             "Published mapping does not match its release manifest"),
            (dict(mapping_fields={"r8MapId": "not-a-map-id"}),
             "Invalid mapping metadata"),
            (dict(mapping_fields={"r8MapId": "b" * 64}),
             "mapping R8 map ID differs"),
        )
        for options, message in cases:
            with self.subTest(options=options), self.assertRaisesRegex(ValueError, message):
                self.audit_published("v1.5.1", 152, **options)
        with self.assertRaisesRegex(ValueError, "missing the R8 pg_map_hash header"):
            self.audit_published(
                "v1.5.1", 152,
                download_overrides={"mapping-v1.5.1.txt": b"X" + self.mapping.read_bytes()[1:]},
            )
        with self.assertRaisesRegex(ValueError, "Downloaded mapping digest or size differs"):
            self.audit_published("v1.5.1", 152, download_overrides={
                "mapping-v1.5.1.txt": self.mapping.read_bytes().replace(b"9.5.28", b"9.5.29")})

    def test_history_checks_mapping_body_even_when_outer_digests_match(self):
        # The fixture computes both the manifest and inventory digests from these same corrupt bytes.
        self.mapping.write_bytes(self.mapping.read_bytes().replace(b"index", b"value"))
        with self.assertRaisesRegex(ValueError, "mapping body .*pg_map_hash"):
            self.audit_published("v1.5.1", 152)

    def test_legacy_manifest_without_mapping_keeps_compatibility(self):
        self.assertEqual(self.audit_published("v1.5.1", 152, legacy_manifest=True), (153, "1.5.2"))

    def test_history_rejects_extra_apk_with_manifest_but_keeps_legacy_compatibility(self):
        extra_apk = [dict(name="old.APK")]
        with self.assertRaisesRegex(ValueError, "unexpected APK assets"):
            self.audit_published("v1.5.1", 152, extra_assets=extra_apk)

        legacy_channel = release.load(self.root / "version/stable.json")
        self.assertEqual(
            self.audit_published("v1.5.1", 152, legacy_channel=legacy_channel,
                                 asset_fields={"digest": None}, extra_assets=extra_apk),
            (153, "1.5.2"),
        )

    def test_legacy_channel_without_api_digest_must_still_agree_with_live_logs(self):
        data = release.load(self.root / "version/stable.json")
        self.assertEqual(self.audit_published("v1.5.1", 152, legacy_channel=data, asset_fields={"digest": None}),
                         (153, "1.5.2"))
        data["versionCode"] = data["versionLogs"][0]["code"] = 154
        with self.assertRaisesRegex(ValueError, "disagrees with the live stable log"):
            self.audit_published("v1.5.1", 154, legacy_channel=data, asset_fields={"digest": None})

    def test_unbackfilled_legacy_channel_asset_reserves_its_code(self):
        tag = "v1.5.2-beta.1"
        data = dict(versionName=tag[1:], versionCode=153, changelog=tag, fileSize=1_200_000,
                    sha256="c" * 64, downloadUrl=release.download_url(tag),
                    versionLogs=[dict(name=tag[1:], code=153, desc="Beta")])
        with self.assertRaisesRegex(ValueError, "exceed every published"):
            self.audit_published(tag, 153, legacy_channel=data)
        with self.assertRaisesRegex(ValueError, "artifact URL mismatch"):
            self.audit_published(tag, 153, legacy_channel=dict(data, downloadUrl=release.download_url("v1.5.1")))

    def test_pre_manifest_history_requires_exact_published_apk(self):
        repo = "84593320z/GKD-XA"
        apk = dict(name="gkd-x-v1.2.7.apk", id=581087304, state="uploaded", size=3_559_584,
                   digest="sha256:6e97d231d97ffc013979844cf12034510dae6b9cd9bd11c61aa6b69d2aad11fd")
        old = dict(tag_name="v1.2.7", id=393614525, draft=False, prerelease=False, assets=[apk])

        def audit(item, repository=repo):
            with patch.object(release.subprocess, "check_output", return_value=json.dumps([[item]])):
                return release.audit_published_release_versions(self.root, "v1.5.2", self.root, repository)

        self.assertEqual(release._pre_manifest_code(repo, old), 101)
        audit(old)
        with patch.object(release, "identity", return_value=(101, "1.5.2")), self.assertRaisesRegex(
                ValueError, "exceed every published"):
            audit(old)
        for attrs in (dict(id=0), dict(tag_name="v1.2.8"), dict(assets=[]), dict(assets=[apk, apk]),
                      dict(assets=[apk, dict(name="extra.APK")]),
                      dict(assets=[apk, dict(name="release-manifest.json", state="starter")])):
            with self.subTest(attrs=attrs), self.assertRaises(ValueError):
                audit(dict(old, **attrs))
        for change in (dict(id=0), dict(size=1), dict(digest=None), dict(digest="sha256:" + "f" * 64),
                       dict(state="starter"), dict(name="another.apk")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                audit(dict(old, assets=[dict(apk, **change)]))
        with self.assertRaisesRegex(ValueError, "no version metadata asset"):
            audit(old, "example/repo")

    def test_main_semver_floor_applies_to_new_publication_and_delayed_recovery(self):
        args = self.published_backfill_args()
        path = self.root / "version/stable.json"
        data = release.load(path)
        data["versionLogs"].append(dict(name="1.5.10", code=151, desc="Higher SemVer, lower code"))
        release.save(path, data)
        before = path.read_bytes()
        with self.assertRaisesRegex(ValueError, "not newer than live release v1.5.10"):
            release.validate(self.root, "v1.5.2", require_unpromoted=True)
        with self.assertRaisesRegex(ValueError, "not newer than live release v1.5.10"):
            release.validate_live_release(self.root, "v1.5.2", self.root)
        args.root = self.root / "main"
        shutil.copytree(self.root / "version", args.root / "version")
        data["versionLogs"].pop()
        release.save(path, data)
        with self.assertRaisesRegex(ValueError, "not newer than live release v1.5.10"):
            self.backfill(args)
        self.assertEqual((args.root / "version/stable.json").read_bytes(), before)

    def test_live_validation_rejects_same_semver_beta_alias_as_regression(self):
        self.configure_beta_release()
        (self.root / "gkd-app/build.gradle.kts").write_text(
            'versionCode = 153; versionName = "1.5.2-beta.2"', encoding="utf-8")
        (self.root / "CHANGELOG.md").write_text(
            "## v1.5.2-beta.2（2026-11-18）\nBeta 2\n\n" +
            (self.root / "CHANGELOG.md").read_text(encoding="utf-8"), encoding="utf-8")
        live = self.root / "live"
        (live / "version").mkdir(parents=True)
        for channel in ("stable", "beta"):
            shutil.copyfile(self.root / f"version/{channel}.json", live / f"version/{channel}.json")
        self.assertEqual(release.semver_key("v1.5.2-beta.2"), release.semver_key("v1.5.2-beta-2"))
        page = [[dict(tag_name="v1.5.2-beta-2", draft=False, prerelease=True, assets=[])]]
        with patch.object(release.subprocess, "check_output", return_value=json.dumps(page)):
            with self.assertRaisesRegex(ValueError, "not newer than published release"):
                release.validate_live_release(self.root, "v1.5.2-beta.2", live,
                                              check_published=True, repository="example/repo")

    def test_draft_release_rejects_unexpected_apk_assets(self):
        release.validate_draft_apk_assets("v1.5.2", [dict(name="GKD-XA-v1.5.2.apk")])
        with self.assertRaisesRegex(ValueError, "unexpected APK assets"):
            release.validate_draft_apk_assets("v1.5.2", [
                dict(name="GKD-XA-v1.5.2.apk"), dict(name="old-v1.5.1.apk")
            ])

    def test_historical_log_without_a_client_description_is_rejected(self):
        self.configure_beta_release()
        path = self.root / "version/beta.json"
        data = release.load(path)
        del data["versionLogs"][0]["desc"]
        release.save(path, data)
        with self.assertRaisesRegex(ValueError, "desc"):
            self.pack()

    def test_candidate_description_uses_utf8_body_and_never_omits_desc(self):
        tag = self.configure_beta_release()
        for body in ("修复更新\n\n- 中文", ""):
            with self.subTest(body=body):
                release.write_lf(self.root / "CHANGELOG.md", f"## 未发布\n\n## {tag}\n{body}\n\n## v1.5.1\nPrevious")
                self.pack()
                candidate = release.load(self.args.output_dir / "beta.json")
                self.assertEqual(candidate["versionLogs"][0]["desc"], body or tag)

    def test_inactive_asset_preserves_formatting_and_normalizes_checkout_newlines(self):
        for channel in ("beta", "stable"):
            with self.subTest(inactive=channel):
                if channel == "stable":
                    self.configure_beta_release()
                source = self.root / f"version/{channel}.json"
                lf = source.read_bytes() + b"\n"
                crlf = lf.replace(b"\n", b"\r\n")
                source.write_bytes(crlf)
                self.pack()
                self.assertEqual(source.read_bytes(), crlf)
                self.assertEqual((self.args.output_dir / f"{channel}.json").read_bytes(), lf)

    def test_first_versioned_changelog_heading_must_match_source(self):
        path = self.root / "CHANGELOG.md"
        old = path.read_text(encoding="utf-8")
        release.write_lf(path, "## 未发布\n\n## v1.6.0-beta.1\n\n" + old)
        with self.assertRaisesRegex(ValueError, "first release section"):
            release.validate(self.root)


    def test_rejects_missing_wrong_or_extra_certificate(self):
        for signers in ([], ["0" * 64], [release.RELEASE_SIGNER_SHA256, "0" * 64]):
            self.signers = signers
            with self.subTest(signers=signers), self.assertRaises(ValueError):
                self.pack()
            self.assertFalse(self.args.output_dir.exists())

    def test_rejects_apk_package_or_version_mismatch(self):
        for old, new in (("li.songe.gkdx", "other.package"), ("153", "152"), ("1.5.2", "1.5.1")):
            saved = self.badging
            self.badging = saved.replace(old, new)
            with self.subTest(field=old), self.assertRaises(ValueError):
                self.pack()
            self.badging = saved
            self.assertFalse(self.args.output_dir.exists())

    def test_rejects_tag_mismatch(self):
        self.args.tag = "v1.5.1"
        with self.assertRaises(ValueError):
            self.pack()
        self.assertFalse(self.args.output_dir.exists())

    def test_rejects_unexpected_artifact_size(self):
        self.apk.write_bytes(b"small")
        with self.assertRaises(ValueError):
            self.pack()
        self.assertFalse(self.args.output_dir.exists())

    def test_package_rejects_mapping_from_another_apk_or_without_an_id(self):
        for header, error in (
            ("# compiler: R8\n", "must contain one R8 map ID"),
            ("# pg_map_id: " + "b" * 64 + "\n", "does not match the APK"),
        ):
            with self.subTest(header=header):
                self.mapping.write_bytes(header.encode("ascii") + self.mapping_hash_line(self.mapping_body) + self.mapping_body)
                with self.assertRaisesRegex(ValueError, error):
                    self.pack()
                self.assertFalse(self.args.output_dir.exists())

    def test_package_rejects_missing_malformed_or_duplicate_mapping_hash(self):
        line = self.mapping_hash_line(self.mapping_body)
        # Even a digest computed over the second hash line must not make a duplicate valid.
        second = b"a.Class -> b:\n" * 400 + line + self.mapping_body
        for reason, content in (
            ("missing", self.mapping_body),
            ("algorithm", line.replace(b"SHA-256", b"SHA-1") + self.mapping_body),
            ("short", line[:-2] + b"\n" + self.mapping_body),
            ("non-hex", line[:-2] + b"z\n" + self.mapping_body),
            ("suffix", line[:-1] + b" extra\n" + self.mapping_body),
            ("malformed then valid", b"# pg_map_hash: invalid\n" + line + self.mapping_body),
            ("duplicate", self.mapping_hash_line(second) + second),
        ):
            with self.subTest(reason=reason):
                self.mapping.write_bytes(self.mapping_header + content)
                with self.assertRaisesRegex(ValueError, "pg_map_hash"):
                    self.pack()
                self.assertFalse(self.args.output_dir.exists())

    def test_package_rejects_truncated_or_corrupt_mapping_even_with_matching_id(self):
        body = self.mapping_body
        line = self.mapping_hash_line(body)
        for reason, content in (
            ("header only", line),
            ("empty with matching hash", self.mapping_hash_line(b"")),
            ("partial body", line + body[:-1]),
            ("changed byte", line + body.replace(b"index", b"value")),
            ("changed newlines", line + body.replace(b"\n", b"\r\n")),
        ):
            with self.subTest(reason=reason):
                self.mapping.write_bytes(self.mapping_header + content)
                with self.assertRaisesRegex(ValueError, "pg_map_hash"):
                    self.pack()
                self.assertFalse(self.args.output_dir.exists())

    def test_mapping_hash_covers_raw_bytes_after_the_hash_line(self):
        body = self.mapping_body.replace(b"\n", b"\r\n")
        content = (self.mapping_header + self.mapping_hash_line(body)).replace(b"\n", b"\r\n") + body
        self.mapping.write_bytes(content)
        self.pack()
        manifest = release.load(self.args.output_dir / "release-manifest.json")
        self.assertEqual(manifest["mapping"]["sha256"], hashlib.sha256(content).hexdigest())

    def published_backfill_args(self):
        self.pack()
        manifest_path = self.args.output_dir / "release-manifest.json"
        manifest = release.load(manifest_path)
        channel = release.release_channel(self.args.tag)
        metadata = self.args.output_dir / f"{channel}.json"
        published_path = self.root / "published-release.json"
        mapping = manifest["mapping"]
        release.save(published_path, {
            "draft": False,
            "prerelease": channel == "beta",
            "tag_name": self.args.tag,
            "assets": [
                {"name": manifest["asset"], "size": manifest["fileSize"],
                 "digest": f'sha256:{manifest["sha256"]}', "state": "uploaded"},
                {"name": mapping["asset"], "size": mapping["fileSize"],
                 "digest": f'sha256:{mapping["sha256"]}', "state": "uploaded"},
                {"name": metadata.name, "size": metadata.stat().st_size,
                 "digest": f"sha256:{release.sha256_file(metadata)}", "state": "uploaded"},
                {"name": manifest_path.name, "size": manifest_path.stat().st_size,
                 "digest": f"sha256:{release.sha256_file(manifest_path)}", "state": "uploaded"},
            ],
        })
        return argparse.Namespace(root=self.root, manifest=manifest_path, published_release=published_path,
                                  channel_metadata=metadata, tag=self.args.tag,
                                  commit=self.git_commit or "a" * 40)


    def backfill(self, args):
        with patch.object(release, "ROOT", self.root):
            release.backfill(args)

    def test_backfill_is_idempotent_without_rewriting_files(self):
        args = self.published_backfill_args()
        manifest = release.load(args.manifest)
        stable = self.root / "version/stable.json"
        beta = self.root / "version/beta.json"
        expected_stable = release.load(args.channel_metadata)
        self.assertEqual(expected_stable["versionLogs"][0], dict(code=153, name="1.5.2", desc="Release"))
        self.assertEqual(expected_stable["sha256"], manifest["sha256"])
        self.assertEqual(release.load(stable)["versionName"], "1.5.1")
        self.assertNotIn(expected_stable["downloadUrl"].encode(), stable.read_bytes())
        beta_before = beta.read_bytes()
        self.backfill(args)
        self.assertEqual(release.load(stable), expected_stable)
        self.assertEqual(beta.read_bytes(), beta_before)
        channels = [stable, beta]
        before = [path.read_bytes() for path in channels]
        with patch.object(release, "save") as save:
            self.backfill(args)
        save.assert_not_called()
        self.assertEqual([path.read_bytes() for path in channels], before)

    def test_published_historical_release_can_be_backfilled_after_other_channel_advances(self):
        args = self.published_backfill_args()
        stable = self.root / "version/stable.json"
        beta = release.load(self.root / "version/beta.json")
        beta.update(
            versionCode=154,
            versionName="1.5.3-beta.1",
            changelog="v1.5.3-beta.1\nLater beta",
            downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.3-beta.1/GKD-XA-v1.5.3-beta.1.apk",
            versionLogs=[
                dict(code=154, name="1.5.3-beta.1", desc="Later beta"),
                dict(code=152, name="1.5.1-beta.1", desc="Previous beta"),
            ],
        )
        release.save(self.root / "version/beta.json", beta)
        # The stable release is missing from main entirely when its first promotion is retried.
        self.assertEqual(release.load(stable)["versionCode"], 152)
        self.backfill(args)
        self.assertEqual(release.load(stable)["versionCode"], 153)
        self.assertEqual(release.load(self.root / "version/beta.json"), beta)
        stable_before = stable.read_bytes()

        self.backfill(args)

        self.assertEqual(stable.read_bytes(), stable_before)

    def test_published_historical_release_rejects_cross_channel_code_rebinding(self):
        args = self.published_backfill_args()
        beta_path = self.root / "version/beta.json"
        beta = release.load(beta_path)
        beta.update(
            versionCode=153,
            versionName="1.5.2-beta.1",
            changelog="v1.5.2-beta.1\nConflicting beta",
            downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.2-beta.1/GKD-XA-v1.5.2-beta.1.apk",
            versionLogs=[
                dict(code=153, name="1.5.2-beta.1", desc="Conflicting beta"),
                dict(code=152, name="1.5.1-beta.1", desc="Previous beta"),
            ],
        )
        release.save(beta_path, beta)
        with self.assertRaisesRegex(ValueError, "already bound to another beta release"):
            self.backfill(args)

    def test_backfill_preserves_intermediate_main_release_logs(self):
        self.args.tag = "v1.5.3"
        (self.root / "gkd-app/build.gradle.kts").write_text(
            'versionCode = 154; versionName = "1.5.3"', encoding="utf-8"
        )
        (self.root / "CHANGELOG.md").write_text(
            "## v1.5.3（2026-11-18）\nLatest tag\n\n" +
            (self.root / "CHANGELOG.md").read_text(encoding="utf-8"),
            encoding="utf-8",
        )
        self.badging = "package: name='li.songe.gkdx' versionCode='154' versionName='1.5.3'"
        args = self.published_backfill_args()

        main = self.root / "metadata-main"
        (main / "version").mkdir(parents=True)
        current = release.load(self.root / "version/stable.json")
        current.update(
            versionCode=153,
            versionName="1.5.2",
            changelog="v1.5.2\nMain intermediate release",
            downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.2/GKD-XA-v1.5.2.apk",
            versionLogs=[
                dict(code=153, name="1.5.2", desc="Main intermediate release"),
                dict(code=152, name="1.5.1", desc="Previous"),
            ],
        )
        release.save(main / "version/stable.json", current)
        release.save(main / "version/beta.json", release.load(self.root / "version/beta.json"))
        args.root = main

        self.backfill(args)

        updated = release.load(main / "version/stable.json")
        self.assertEqual(updated["versionCode"], 154)
        self.assertEqual(
            [(item["code"], item["name"]) for item in updated["versionLogs"]],
            [(154, "1.5.3"), (153, "1.5.2"), (152, "1.5.1")],
        )
        self.assertEqual(updated["versionLogs"][1]["desc"], "Main intermediate release")

    def beta_metadata_main(self):
        main = self.root / "metadata-main"
        version = main / "version"
        version.mkdir(parents=True)
        stable = release.load(self.root / "version/stable.json")
        release.save(version / "stable.json", stable)
        beta = dict(versionCode=152, versionName="1.5.1-beta.1", changelog="v1.5.1-beta.1\nPrevious beta",
                    fileSize=1_200_000, sha256="a" * 64,
                    downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.1-beta.1/GKD-XA-v1.5.1-beta.1.apk",
                    versionLogs=[dict(code=152, name="1.5.1-beta.1", desc="Earlier"),
                                 dict(code=151, name="1.5.0-beta.1", desc="Oldest")])
        release.save(version / "beta.json", beta)
        return main

    def test_beta_release_promotes_full_metadata_only_after_publication(self):
        tag = self.configure_beta_release()
        beta_path = self.root / "version/beta.json"
        stable_path = self.root / "version/stable.json"
        beta_before = beta_path.read_bytes()
        stable_before = stable_path.read_bytes()
        candidate = release.channel_metadata(self.root, 153, "1.5.2-beta.1", tag)
        self.assertNotIn(candidate["downloadUrl"].encode(), beta_before)
        self.assertEqual(release.load(beta_path)["versionName"], "1.5.1-beta.1")

        def git(*args):
            result = subprocess.run(["git", *args], cwd=self.root, check=True, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            return result.stdout.strip()

        git("init", "--quiet")
        git("checkout", "-b", "main")
        git("config", "user.name", "Release metadata tests")
        git("config", "user.email", "release-metadata-test@example.invalid")
        git("add", "CHANGELOG.md", "gkd-app/build.gradle.kts", "version/beta.json", "version/stable.json")
        git("commit", "-m", "Keep candidate out of live beta metadata")
        self.git_commit = git("rev-parse", "HEAD")
        git("tag", tag)
        ancestor = subprocess.run(["git", "merge-base", "--is-ancestor", tag, "main"], cwd=self.root)
        self.assertEqual(ancestor.returncode, 0, "tagged source must be an ancestor of main")
        self.assertEqual(release.validate(self.root, tag, require_unpromoted=True), (153, "1.5.2-beta.1"))

        args = self.published_backfill_args()
        args.root = self.root
        published = release.load(args.published_release)
        self.assertEqual(published["tag_name"], tag)
        self.assertIs(published["draft"], False)
        manifest = release.load(args.manifest)
        candidate_asset = release.load(args.channel_metadata)
        self.assertEqual(candidate_asset, dict(candidate, fileSize=manifest["fileSize"], sha256=manifest["sha256"]))
        self.assertEqual(beta_path.read_bytes(), beta_before)
        self.backfill(args)
        self.assertEqual(release.load(beta_path), candidate_asset)
        self.assertEqual(stable_path.read_bytes(), stable_before)
        self.assertEqual((release.load(beta_path)["fileSize"], release.load(beta_path)["sha256"]),
                         (manifest["fileSize"], manifest["sha256"]))

    def test_unpromoted_candidate_code_must_exceed_other_channel_history(self):
        stable_candidate = self.root / "version/beta.json"
        beta = release.load(stable_candidate)
        beta.update(
            versionCode=153,
            versionName="1.5.2-beta.1",
            changelog="v1.5.2-beta.1\nBeta",
            downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.2-beta.1/GKD-XA-v1.5.2-beta.1.apk",
            versionLogs=[
                dict(code=153, name="1.5.2-beta.1", desc="Beta"),
                dict(code=152, name="1.5.1-beta.1", desc="Previous beta"),
            ],
        )
        release.save(stable_candidate, beta)
        with self.assertRaisesRegex(ValueError, "latest beta release"):
            release.validate(self.root, "v1.5.2", require_unpromoted=True)

        release.save(
            self.root / "version/beta.json",
            dict(
                versionCode=152,
                versionName="1.5.1-beta.1",
                changelog="v1.5.1-beta.1\nPrevious beta",
                fileSize=0,
                downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.1-beta.1/GKD-XA-v1.5.1-beta.1.apk",
                versionLogs=[dict(code=152, name="1.5.1-beta.1", desc="Previous beta")],
            ),
        )
        self.configure_beta_release()
        stable = release.load(self.root / "version/stable.json")
        stable.update(
            versionCode=153,
            versionName="1.5.2",
            changelog="v1.5.2\nStable",
            downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.2/GKD-XA-v1.5.2.apk",
            versionLogs=[
                dict(code=153, name="1.5.2", desc="Stable"),
                dict(code=152, name="1.5.1", desc="Previous"),
            ],
        )
        release.save(self.root / "version/stable.json", stable)
        with self.assertRaisesRegex(ValueError, "latest stable release"):
            release.validate(self.root, "v1.5.2-beta.1", require_unpromoted=True)


    def test_older_beta_candidate_does_not_downgrade_newer_main_beta(self):
        self.configure_beta_release()
        main = self.beta_metadata_main()
        beta = main / "version/beta.json"
        newer = release.load(beta)
        newer.update(versionCode=154, versionName="1.5.2-beta.2", changelog="v1.5.2-beta.2\nNewer beta",
                     downloadUrl="https://github.com/84593320z/GKD-XA/releases/download/v1.5.2-beta.2/GKD-XA-v1.5.2-beta.2.apk",
                      versionLogs=[dict(code=154, name="1.5.2-beta.2", desc="Newer beta")])
        release.save(beta, newer)
        args = self.published_backfill_args()
        args.root = main
        before = beta.read_bytes()
        self.backfill(args)
        self.assertEqual(beta.read_bytes(), before)

    def test_equal_beta_identity_only_backfills_artifact_fields(self):
        self.configure_beta_release()
        main = self.beta_metadata_main()
        args = self.published_backfill_args()
        candidate = release.load(args.channel_metadata)
        beta = main / "version/beta.json"
        current = release.load(beta)
        current.update(versionCode=candidate["versionCode"], versionName=candidate["versionName"],
                       downloadUrl=candidate["downloadUrl"], changelog="v1.5.2-beta.1\nmain changelog remains",
                       versionLogs=[dict(code=153, name=candidate["versionName"], desc="main log remains")])
        release.save(beta, current)
        args.root = main
        manifest = release.load(args.manifest)
        before = release.load(beta)
        self.backfill(args)
        expected = dict(before, fileSize=manifest["fileSize"], sha256=manifest["sha256"])
        self.assertEqual(release.load(beta), expected)


    def test_unpublished_beta_release_does_not_promote_candidate_metadata(self):
        self.configure_beta_release()
        main = self.beta_metadata_main()
        args = self.published_backfill_args()
        args.root = main
        published = release.load(args.published_release)
        release.save(args.published_release, dict(published, draft=True))
        candidate = release.load(args.channel_metadata)
        stable = main / "version/stable.json"
        beta = main / "version/beta.json"
        before = [stable.read_bytes(), beta.read_bytes()]
        self.assertNotEqual(release.load(beta)["downloadUrl"], candidate["downloadUrl"])
        with self.assertRaisesRegex(ValueError, "Release is not published"):
            self.backfill(args)
        self.assertEqual([stable.read_bytes(), beta.read_bytes()], before)
        self.assertNotEqual(release.load(beta)["downloadUrl"], candidate["downloadUrl"])

    def test_channel_asset_and_tagged_candidate_must_both_match_before_promotion(self):
        for channel in ("stable", "beta"):
            with self.subTest(channel=channel):
                if channel == "beta":
                    self.configure_beta_release()
                args = self.published_backfill_args()
                published = release.load(args.published_release)
                apk, mapping, metadata, manifest = published["assets"]
                for assets in ([], [metadata, metadata], [dict(metadata, name="other.json")],
                               [dict(metadata, size=1)], [dict(metadata, digest="sha256:" + "0" * 64)],
                               [dict(metadata, state="starter")]):
                    release.save(args.published_release, dict(published, assets=[apk, mapping, manifest, *assets]))
                    with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "metadata asset"):
                        self.backfill(args)
                    save.assert_not_called()
                # A valid GitHub digest alone is insufficient if the downloaded data was substituted.
                candidate = release.load(args.channel_metadata)
                candidate["versionLogs"][0]["desc"] = "unexpected release text"
                release.save(args.channel_metadata, candidate)
                metadata.update(size=args.channel_metadata.stat().st_size,
                                digest=f"sha256:{release.sha256_file(args.channel_metadata)}")
                release.save(args.published_release, published)
                with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "tagged candidate"):
                    self.backfill(args)
                save.assert_not_called()

    def test_both_channels_ignore_stale_or_conflicting_promotions(self):
        for channel in ("stable", "beta"):
            with self.subTest(channel=channel):
                if channel == "beta":
                    self.configure_beta_release()
                args = self.published_backfill_args()
                args.root = self.root / f"main-{channel}"
                (args.root / "version").mkdir(parents=True)
                main_file = args.root / f"version/{channel}.json"
                other_channel = "beta" if channel == "stable" else "stable"
                shutil.copyfile(self.root / f"version/{other_channel}.json", args.root / f"version/{other_channel}.json")
                candidate = release.load(args.channel_metadata)
                for fields in (dict(versionCode=154), dict(versionName="1.6.0"),
                               dict(downloadUrl="https://example.invalid/conflicting.apk")):
                    release.save(main_file, dict(candidate, **fields))
                    with patch.object(release, "save") as save:
                        self.backfill(args)
                    save.assert_not_called()


    def test_backfill_skips_nonmatching_channel_without_rewriting_it(self):
        args = self.published_backfill_args()
        beta = self.root / "version/beta.json"
        stable = self.root / "version/stable.json"
        original = release.load(beta)
        for changes in (
            dict(versionName="1.5.3", downloadUrl="https://example.test/new.apk"),
            dict(versionName="1.5.3"),
            dict(downloadUrl="https://example.test/other-artifact.apk"),
        ):
            with self.subTest(changes=changes):
                release.save(beta, dict(original, **changes))
                # Preserve intentionally nonstandard formatting as well as the data.
                with beta.open("ab") as stream:
                    stream.write(b"\n")
                before = beta.read_bytes()
                self.backfill(args)
                self.assertEqual(beta.read_bytes(), before)
                self.assertEqual(release.load(stable)["sha256"], release.load(args.manifest)["sha256"])

    def test_backfill_checks_published_mapping_before_writing_metadata(self):
        args = self.published_backfill_args()
        published = release.load(args.published_release)
        apk, mapping, beta, manifest = published["assets"]
        for candidates in (
            [], [mapping, mapping], [dict(mapping, name="mapping-v1.5.1.txt")],
            [dict(mapping, digest="sha256:" + "b" * 64)], [dict(mapping, size=mapping["size"] + 1)],
            [dict(mapping, state="starter")],
        ):
            with self.subTest(candidates=candidates):
                release.save(args.published_release, dict(published, assets=[apk, *candidates, beta, manifest]))
                message = ("Published mapping does not match" if len(candidates) == 1 and
                           candidates[0]["name"] == mapping["name"] and candidates[0]["state"] == "uploaded"
                           else "no unique uploaded mapping-v1.5.2.txt asset")
                with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, message):
                    self.backfill(args)
                save.assert_not_called()

    def test_tokenless_backfill_checks_mapping_body_even_when_outer_digests_match(self):
        args = self.published_backfill_args()
        manifest, published = release.load(args.manifest), release.load(args.published_release)
        mapping = args.manifest.parent / manifest["mapping"]["asset"]
        mapping.write_bytes(mapping.read_bytes().replace(b"index", b"value"))
        manifest["mapping"]["sha256"] = release.sha256_file(mapping)
        release.save(args.manifest, manifest)
        for path in (mapping, args.manifest):
            asset = next(item for item in published["assets"] if item["name"] == path.name)
            asset.update(size=path.stat().st_size, digest=f"sha256:{release.sha256_file(path)}")
        release.save(args.published_release, published)
        with patch.dict(os.environ, {}, clear=True), patch.object(release.subprocess, "run") as run, \
                patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "mapping body .*pg_map_hash"):
            self.backfill(args)
        run.assert_not_called()
        save.assert_not_called()

    def test_backfill_refuses_malformed_mapping_manifest_metadata(self):
        args = self.published_backfill_args()
        manifest = release.load(args.manifest)
        mapping = manifest["mapping"]
        for invalid in (None, dict(mapping, asset="mapping-v1.5.1.txt"), dict(mapping, r8MapId="a")):
            with self.subTest(mapping=invalid):
                release.save(args.manifest, dict(manifest, mapping=invalid))
                with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "Invalid mapping"):
                    self.backfill(args)
                save.assert_not_called()

    def test_backfill_accepts_legacy_manifest_without_mapping(self):
        args = self.published_backfill_args()
        manifest = release.load(args.manifest)
        mapping = manifest.pop("mapping")
        release.save(args.manifest, manifest)
        published = release.load(args.published_release)
        published["assets"] = [asset for asset in published["assets"] if asset["name"] != mapping["asset"]]
        manifest_asset = next(asset for asset in published["assets"] if asset["name"] == "release-manifest.json")
        manifest_asset.update(size=args.manifest.stat().st_size, digest=f"sha256:{release.sha256_file(args.manifest)}")
        release.save(args.published_release, published)
        self.backfill(args)
        stable = release.load(self.root / "version/stable.json")
        self.assertEqual(stable["sha256"], manifest["sha256"])

    def test_backfill_checks_downloaded_manifest_before_accepting_legacy_fallback(self):
        args = self.published_backfill_args()
        valid = release.load(args.published_release)
        apk, mapping, channel, manifest = valid["assets"]
        for assets in ([], [manifest, manifest], [dict(manifest, state="starter")],
                       [dict(manifest, size=1)], [dict(manifest, digest="sha256:" + "b" * 64)]):
            with self.subTest(assets=assets):
                release.save(args.published_release, dict(valid, assets=[apk, mapping, channel, *assets]))
                with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "release-manifest.json"):
                    self.backfill(args)
                save.assert_not_called()
        release.save(args.published_release, valid)
        edited = release.load(args.manifest)
        edited.pop("mapping")
        release.save(args.manifest, edited)
        with patch.object(release, "save") as save, self.assertRaisesRegex(ValueError, "release-manifest.json"):
            self.backfill(args)
        save.assert_not_called()

    def test_backfill_refuses_a_draft_or_mismatched_published_apk(self):
        args = self.published_backfill_args()
        valid = release.load(args.published_release)
        asset = valid["assets"][0]
        for state in (dict(valid, draft=True), dict(valid, prerelease=True), dict(valid, tag_name="v1.5.1"),
                      dict(valid, assets=[*valid["assets"], dict(asset, name="old.APK")]),
                      dict(valid, assets=[dict(asset, state="starter")]),
                      dict(valid, assets=[dict(asset, digest="sha256:" + "b" * 64)]),
                      dict(valid, assets=[dict(asset, size=asset["size"] + 1)]),
                      dict(valid, assets=[])):
            with self.subTest(state=state):
                release.save(args.published_release, state)
                with patch.object(release, "save") as save, self.assertRaises(ValueError):
                    self.backfill(args)
                save.assert_not_called()

    def test_backfill_refuses_a_manifest_from_another_tag_commit_or_signer(self):
        args = self.published_backfill_args()
        valid = release.load(args.manifest)
        for changes in (dict(tag="v1.5.1"), dict(commit="b" * 40), dict(signerSha256="0" * 64)):
            with self.subTest(changes=changes):
                release.save(args.manifest, dict(valid, **changes))
                with patch.object(release, "save") as save, self.assertRaises(ValueError):
                    self.backfill(args)
                save.assert_not_called()

    def test_backfill_rejects_float_manifest_version_code_without_writing(self):
        args = self.published_backfill_args()
        manifest = release.load(args.manifest)
        manifest["versionCode"] = float(manifest["versionCode"])
        release.save(args.manifest, manifest)

        published = release.load(args.published_release)
        manifest_asset = next(asset for asset in published["assets"]
                              if asset["name"] == "release-manifest.json")
        manifest_asset.update(size=args.manifest.stat().st_size,
                              digest=f"sha256:{release.sha256_file(args.manifest)}")
        release.save(args.published_release, published)

        with patch.object(release, "save") as save, self.assertRaisesRegex(
                ValueError, "Invalid versionCode in the published manifest"):
            self.backfill(args)
        save.assert_not_called()


def write_client_fixtures(directory):
    """Feed the exact promoted bytes into UpdateChannelMetadataTest, offline, without Android tools."""
    for channel in ("stable", "beta"):
        case = ReleaseMetadataTest()
        try:
            case.setUp()
            if channel == "beta":
                case.configure_beta_release()
            args = case.published_backfill_args()
            case.backfill(args)
            promoted = case.root / f"version/{channel}.json"
            case.assertEqual(promoted.read_bytes(), args.channel_metadata.read_bytes())
            shutil.copyfile(promoted, directory / promoted.name)
        finally:
            case.doCleanups()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--client-fixtures":
        write_client_fixtures(Path(sys.argv[2]))
    else:
        unittest.main()
