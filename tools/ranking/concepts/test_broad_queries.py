import sqlite3
import unittest
from contextlib import closing

import broad_queries as broad


def word(i):
    return "fixture" + chr(97 + i // 26) + chr(97 + i % 26)


class SamplingTest(unittest.TestCase):
    def test_deterministic_distinct_queries_with_benchmark_exclusion(self):
        with closing(sqlite3.connect(":memory:")) as db:
            db.execute("CREATE TABLE term(acronym, pref_label, descendant_count, obsolete)")
            values = [("CL", word(i), i, 0) for i in range(675)]
            values += [("CL", word(i)[-2:] + "broadexample", 0, 0) for i in range(410)]
            values += [("CL", word(i) + " assay", 0, 0) for i in range(200)]
            values += [("CL", "retired", 100000, 1)]
            db.executemany("INSERT INTO term VALUES(?,?,?,?)", values)
            first = broad.generate(db, [word(674).upper()], 10)
            db.execute("PRAGMA reverse_unordered_selects=ON")
            self.assertEqual(first, broad.generate(db, [word(674)], 10))
            self.assertNotEqual(first, broad.generate(db, [word(674)], 11))
            labels = {x["query"].lower() for x in first}
            self.assertEqual(1000, len(labels))
            self.assertEqual(1000, len({x["id"] for x in first}))
            self.assertTrue({"cell", "heart", "cancer"} <= labels)
            self.assertFalse({word(674), "retired"} & labels)
            with self.assertRaises(ValueError):
                broad.generate(db, ["heart"], 10)
            db.execute("DELETE FROM term")
            with self.assertRaisesRegex(ValueError, "Too few"):
                broad.generate(db, [], 10)


if __name__ == "__main__":
    unittest.main()
