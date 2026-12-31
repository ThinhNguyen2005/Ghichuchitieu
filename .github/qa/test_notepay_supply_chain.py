import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("supply_chain", Path(__file__).with_name("notepay-supply-chain.py"))
supply = importlib.util.module_from_spec(spec)
spec.loader.exec_module(supply)


def graph(full, play):
    return {
        "repositories": {"dependencies": ["https://repo.maven.apache.org/maven2"]},
        "graphs": {
            f: {"components": rows, "edges": [{"from": ":app", "to": row, "constraint": False} for row in rows]}
            for f, rows in zip(supply.FLAVORS, (full, play), strict=True)
        },
    }


class SupplyChainTest(unittest.TestCase):
    def test_changed_transitive_dependency_reported_by_flavor(self):
        old = graph(["example:root:1", "example:indirect:1"], ["example:root:1"])
        new = graph(["example:root:1", "example:indirect:2"], ["example:root:1"])
        new["graphs"][supply.FLAVORS[0]]["edges"][1]["from"] = "example:root:1"
        delta = supply.difference(old, new)
        self.assertEqual(delta[supply.FLAVORS[0]], {
            "added": ["example:indirect:2"], "removed": ["example:indirect:1"],
        })
        self.assertEqual(delta[supply.FLAVORS[1]], {"added": [], "removed": []})

    def test_graph_rejects_empty_flavor_and_dangling_edge(self):
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp) / "graph.json"
            fixture.write_text(json.dumps(graph(["example:a:1"], [])))
            with self.assertRaisesRegex(ValueError, "empty Maven graph"):
                supply.load_graph(fixture)
            data = graph(["example:a:1"], ["example:b:1"])
            data["graphs"][supply.FLAVORS[1]]["edges"][0]["to"] = "example:c:1"
            fixture.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "dependency edges"):
                supply.load_graph(fixture)

    def test_wrapper_distribution_mismatch_is_rejected_before_java(self):
        source = (Path.cwd() / "gradle/wrapper/gradle-wrapper.properties").read_text()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            wrapper = root / "gradle/wrapper"
            wrapper.mkdir(parents=True)
            (wrapper / "gradle-wrapper.properties").write_text(source.replace(supply.DISTRIBUTION_SHA, "0" * 64))
            with self.assertRaisesRegex(ValueError, "ZIP URL or SHA-256"):
                supply.verify_wrapper(root)

    def test_modified_jar_rejected_even_with_correct_distribution(self):
        source = (Path.cwd() / "gradle/wrapper/gradle-wrapper.properties").read_text()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            wrapper = root / "gradle/wrapper"
            wrapper.mkdir(parents=True)
            (wrapper / "gradle-wrapper.properties").write_text(source)
            (wrapper / "gradle-wrapper.jar").write_bytes(b"not the approved jar")
            with self.assertRaisesRegex(ValueError, "JAR SHA-256"):
                supply.verify_wrapper(root)

    def test_osv_pending_pages_and_maven_version(self):
        with patch.object(supply, "OSV_URL", "unused"):
            calls = []

            def lookup(queries):
                calls.append(queries)
                if len(calls) == 1:
                    return {"results": [{"vulns": [{"id": "TEST-1"}], "next_page_token": "cursor"}]}
                return {"results": [{"vulns": [{"id": "TEST-2"}]}]}

            self.assertEqual(supply.osv_lookups(["example:module:1"], lookup),
                             {"example:module:1": ["TEST-1", "TEST-2"]})
            self.assertEqual(calls[0][0], {"package": {"ecosystem": "Maven", "name": "example:module"}, "version": "1"})
            self.assertEqual(calls[1][0]["page_token"], "cursor")

    def test_osv_incomplete_does_not_claim_clean(self):
        with self.assertRaisesRegex(ValueError, "Incomplete OSV"):
            supply.osv_lookups(["example:a:1"], lambda _: {"results": []})

    def test_inventory_reports_write_and_secrets_without_values(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            workflows = root / ".github/workflows"
            workflows.mkdir(parents=True)
            (workflows / "review.yml").write_text("""
permissions:
  contents: write
steps:
  - uses: actions/example@v1
  - run: echo ${{ secrets.FIXTURE_SENTINEL }}
""")
            report = supply.workflow_inventory(root)[0]
            self.assertTrue(report["contents_write_signal"])
            self.assertTrue(report["secret_context_signal"])
            self.assertEqual(report["unpinned_action_refs"], ["actions/example@v1"])
            self.assertNotIn("FIXTURE_SENTINEL", json.dumps(report))


if __name__ == "__main__":
    unittest.main()
