from pathlib import Path
import unittest

import yaml


class ListBoundsTest(unittest.TestCase):
    def test_published_page_sizes_are_bounded(self):
        for file in (Path(__file__).resolve().parents[2] / "api").glob("*.yaml"):
            spec = yaml.safe_load(file.read_text())
            for path, methods in spec["paths"].items():
                for operation in methods.values():
                    if not isinstance(operation, dict):
                        continue
                    for parameter in operation.get("parameters", []):
                        name = parameter.get("name")
                        if parameter.get("in") != "query" or name not in {
                            "count", "limit", "perPage", "size", "pageSize"
                        }:
                            continue
                        schema = parameter["schema"]
                        with self.subTest(path=path, name=name):
                            # Hard request limits are part of the OpenAPI contract. A cap
                            # on returned rows still accepts values larger than that cap.
                            capped = "Larger requests are capped." in parameter.get("description", "")
                            field = "x-server-maximum" if capped else "maximum"
                            maximum = schema.get(field)
                            if capped:
                                self.assertNotIn("maximum", schema)
                            else:
                                self.assertNotIn("x-server-maximum", schema)
                            self.assertIsInstance(maximum, int)
                            self.assertGreaterEqual(maximum, schema.get("default", 1))
                            self.assertLessEqual(maximum, 10_000)
                            if "x-server-maximum" in schema:
                                self.assertIn(str(maximum), parameter["description"])
