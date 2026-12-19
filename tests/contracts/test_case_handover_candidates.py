from pathlib import Path
import unittest

import yaml


class CaseHandoverCandidatesContractTest(unittest.TestCase):
    def test_candidate_search_contract_for_counsellors(self):
        spec = Path(__file__).resolve().parents[2] / "api/userservice.yaml"
        provider = yaml.safe_load(spec.read_text())
        operation = provider["paths"].get("/users/case-handover/candidates", {}).get("get")
        self.assertIsNotNone(operation, "Missing GET contract for case handover candidates")
        self.assertEqual(operation["security"], [{"Bearer": []}])
        parameters = {p["name"]: p for p in operation["parameters"]}
        self.assertEqual(set(parameters), {"query", "offset", "count", "archived"})
        for name, default in (("query", ""), ("offset", 0), ("count", 15), ("archived", False)):
            param = parameters[name]
            self.assertEqual(param["in"], "query")
            self.assertFalse(param.get("required", False))
            self.assertEqual(param["schema"]["default"], default)
        self.assertEqual(parameters["offset"]["schema"]["minimum"], 0)
        self.assertEqual(parameters["count"]["schema"]["minimum"], 1)
        self.assertEqual(parameters["count"]["schema"]["maximum"], 200)
        responses = {str(code): value for code, value in operation["responses"].items()}
        self.assertTrue({"200", "400", "401", "403"}.issubset(responses))
        response = responses["200"]["content"]["application/json"]["schema"]
        self.assertEqual(response["$ref"], "#/components/schemas/ConsultantSessionListResponseDTO")
        schemas = provider["components"]["schemas"]
        page = schemas["ConsultantSessionListResponseDTO"]["properties"]
        self.assertEqual(
            page["sessions"]["items"]["$ref"],
            "#/components/schemas/ConsultantSessionResponseDTO",
        )
        row = schemas["ConsultantSessionResponseDTO"]
        self.assertIn("caseHandoverStatus", row["properties"])
        # Session candidates and chat-only list rows share this type. Neither requires both.
        self.assertTrue(set(row.get("required", [])).issubset(row["properties"]))
        self.assertNotIn("chat", row.get("required", []))
        self.assertNotIn("session", row.get("required", []))
