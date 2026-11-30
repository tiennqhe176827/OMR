import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import cv2
import numpy as np
from test_camera_bridge import create_fixture
from android_bridge import Scanner, correct_result, grade_result, key_skeleton, save_key
from omr.visualization import draw_graded_answers


class ManualGradingTests(unittest.TestCase):
    def test_corrections_persist_regrade_and_color_image(self):
        with tempfile.TemporaryDirectory() as directory:
            template, photo, _ = create_fixture(Path(directory) / "fixture")
            scanner = Scanner(directory, str(template))
            result = json.loads(scanner.analyze_file(str(photo)))["result"]
            key = json.loads(key_skeleton("Thi", "Toán", "107", ""))
            key["phan_1"] = {q: "A" for q in key["phan_1"]}
            key["phan_2"] = {q: dict.fromkeys("abcd", "Dung") for q in key["phan_2"]}
            key["phan_3"] = {q: "2.5" for q in key["phan_3"]}
            save_key(directory, json.dumps(key), -1)
            result["phan_1"]["1"].update(status="ambiguous", answer=None)
            result["phan_1"]["2"].update(status="blank", answer=None)
            result["phan_2"]["1"]["a"].update(status="ambiguous", answer=None)
            result["phan_3"]["2"].update(status="ambiguous", value=None)
            result = json.loads(grade_result(directory, json.dumps(result), "Thi", "Toán", ""))
            flagged = {(item["section"], item["question"]): item["fields"]
                       for item in result["review_questions"]}
            self.assertEqual(flagged[("phan_1", "1")], ["value"])
            self.assertNotIn(("phan_1", "2"), flagged)
            self.assertIn("a", flagged[("phan_2", "1")])
            self.assertEqual(flagged[("phan_3", "2")], ["value"])
            for section, q, answers in [("phan_1", "1", {"value": "B"}),
                                        ("phan_2", "1", {"a": "Dung"}),
                                        ("phan_3", "2", {"value": "2,50"})]:
                result = json.loads(correct_result(directory, json.dumps(result), section, q,
                                   json.dumps(answers), "Thi", "Toán", ""))
            details = {(d["section"], d["question"]): d for d in result["grading"]["details"]}
            self.assertEqual(details[("phan_1", "1")]["correct_max"], 0)
            self.assertEqual(details[("phan_2", "1")]["statements"]["a"]["correct_min"], 1)
            self.assertEqual(details[("phan_3", "2")]["correct_min"], 1)
            self.assertEqual(result["phan_3"]["2"]["original_recognition"]["status"], "ambiguous")
            confirmed = {(item["section"], item["question"]) for item in result["review_questions"]}
            self.assertNotIn(("phan_1", "1"), confirmed)
            self.assertNotIn(("phan_3", "2"), confirmed)
            saved = json.loads((Path(directory) / "scans" / (result["capture"]["id"] + ".json")).read_text(encoding="utf-8"))
            self.assertEqual(saved["phan_3"]["2"]["value"], "2,50")
            height = result["alignment"]["canonical_size"]["height"]
            image = cv2.imread(result["graded_image_path"])[-height:]
            self.assertTrue(np.any(np.all(image == (0, 180, 0), axis=2)))
            self.assertTrue(np.any(np.all(image == (0, 0, 230), axis=2)))
            self.assertTrue(np.any(np.all(image == (187, 65, 127), axis=2)))
            with self.assertRaises(ValueError):
                correct_result(directory, json.dumps(result), "phan_3", "2", '{"value":"abc"}', "Thi", "Toán", "")
            with self.assertRaises(ValueError):
                correct_result(directory, json.dumps(result), "phan_1", "2", '{"value":"B"}', "Thi", "Toán", "")
            # Manual answers remain editable, and regrading uses the edited value.
            result = json.loads(correct_result(directory, json.dumps(result), "phan_3", "2", '{"value":"3"}', "Thi", "Toán", ""))
            self.assertEqual(result["phan_3"]["2"]["original_recognition"]["status"], "ambiguous")
            blank = json.loads(correct_result(directory, json.dumps(result), "phan_1", "1",
                               '{"value":{"status":"blank"}}', "Thi", "Toán", ""))
            self.assertEqual(blank["phan_1"]["1"]["status"], "blank")
            self.assertIsNone(blank["phan_1"]["1"]["answer"])
            missing = json.loads(grade_result(directory, json.dumps(result), "Other exam", "Toán", ""))
            self.assertEqual(missing["grading"]["status"], "unavailable")
            gray = cv2.imread(missing["graded_image_path"])[-height:]
            self.assertFalse(np.any(np.all(gray == (0, 180, 0), axis=2)))
            self.assertFalse(np.any(np.all(gray == (0, 0, 230), axis=2)))
            self.assertFalse(np.any(np.all(gray == (187, 65, 127), axis=2)))

    def test_wrong_choice_fills_correct_bubble_in_purple_and_ambiguous_stays_orange(self):
        sheet = np.full((450, 320, 3), 255, dtype=np.uint8)
        bubbles = {key: {"center_canonical": [x, 120], "radius_px": 10}
                   for key, x in (("A", 40), ("B", 100), ("C", 160))}
        scores = {"score_min": 0.25, "score_max": 0.50, "maximum": 3.0}
        result = {
            "phan_1": {"1": {"status": "ok", "answer": "A"},
                       "2": {"status": "ambiguous", "answer": None}},
            "groups": {"P1:Q1": {"bubble_scores": bubbles},
                       "P1:Q2": {"bubble_scores": bubbles, "bubble_states": {"C": "weak"}}},
            "grading": {
                **scores, "status": "review_required", "sections": {"phan_1": scores},
                "details": [{"section": "phan_1", "question": "1", "expected": "B",
                             "correct_min": 0, "correct_max": 0},
                            {"section": "phan_1", "question": "2", "expected": "A",
                             "correct_min": 0, "correct_max": 1}],
            },
        }
        annotated = draw_graded_answers(sheet, result)
        header_height = annotated.shape[0] - sheet.shape[0]
        self.assertGreater(header_height, 0)
        self.assertTrue(np.any(annotated[header_height // 2:header_height, :, :] < 150))
        y = header_height + 120
        np.testing.assert_array_equal(annotated[y, 100], (187, 65, 127))
        np.testing.assert_array_equal(annotated[y, 51], (0, 0, 230))
        np.testing.assert_array_equal(annotated[y, 171], (0, 165, 255))
        np.testing.assert_array_equal(annotated[y, 40], (255, 255, 255))

    def test_image_shows_correct_questions_and_each_true_false_count(self):
        def comparison(low, high=None):
            return {"correct_min": low, "correct_max": low if high is None else high}

        def true_false(question, statements):
            return {"section": "phan_2", "question": question, "statements": dict(zip("abcd", statements))}

        details = [
            {"section": "phan_1", "question": "1", **comparison(1)},
            {"section": "phan_1", "question": "2", **comparison(0)},
            true_false("1", [comparison(1), comparison(0), comparison(1), comparison(1)]),
            true_false("5", [comparison(1), comparison(0, 1), comparison(1), comparison(0)]),
            {"section": "phan_3", "question": "1", **comparison(1)},
        ]
        sheet = np.full((450, 320, 3), 255, dtype=np.uint8)
        with patch("omr.visualization.cv2.putText", wraps=cv2.putText) as put_text:
            draw_graded_answers(sheet, {"grading": {"details": details}})

        labels = {call.args[1] for call in put_text.call_args_list}
        self.assertIn("DUNG 1/2 CAU", labels)
        self.assertIn("DUNG 1/1 CAU", labels)
        self.assertIn("DUNG 5-6/8 Y", labels)
        self.assertIn("CAU 1  3/4", labels)
        self.assertIn("CAU 5  2-3/4", labels)
