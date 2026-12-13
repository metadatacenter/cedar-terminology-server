from contextlib import ExitStack
import gzip
import hashlib
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

from literal_audit import original, owl_xml, xml_fallback


class LiteralAuditTests(unittest.TestCase):
    def test_hash_precedes_archive_expansion(self):
        with TemporaryDirectory() as d, ExitStack() as stack:
            data = BytesIO()
            with zipfile.ZipFile(data, "w") as archive:
                archive.writestr("ontology.ttl", b"source")
            digest = hashlib.sha256(data.getvalue()).hexdigest()
            path = Path(d) / (digest + ".gz")
            path.write_bytes(gzip.compress(data.getvalue()))
            self.assertEqual(original(stack, Path(d), digest).read(), b"source")
            path.write_bytes(gzip.compress(b"unrelated"))
            with self.assertRaisesRegex(ValueError, "digest mismatch"):
                original(stack, Path(d), digest)

    def test_owl_xml_resolves_named_classes_and_ignores_references(self):
        xml = b"""<Ontology xmlns="http://www.w3.org/2002/07/owl#" xml:base="urn:local">
          <Prefix name="ex:" IRI="urn:ex:"/>
          <Declaration><Class IRI="#x"/></Declaration>
          <AnnotationAssertion><AnnotationProperty abbreviatedIRI="ex:def"/>
            <IRI>#x</IRI><Literal>text</Literal></AnnotationAssertion>
          <AnnotationAssertion><AnnotationProperty abbreviatedIRI="ex:def"/>
            <IRI>#x</IRI><IRI>urn:link</IRI></AnnotationAssertion>
          <AnnotationAssertion><AnnotationProperty abbreviatedIRI="ex:def"/>
            <IRI>#other</IRI><Literal>another</Literal></AnnotationAssertion>
          </Ontology>"""
        self.assertEqual(owl_xml(BytesIO(xml), {"urn:local#x"}), ({"urn:local#x"}, {"urn:ex:def": 1}))

    def test_xml_fallback_counts_only_direct_text_on_live_subjects(self):
        xml = b"""<r xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                       xmlns:p="urn:p:" xml:base="https://example.org/a">
          <c rdf:ID="X"><p:def>text</p:def><p:link rdf:resource="other"/></c>
          <c rdf:about="#Y"><p:def>other</p:def></c></r>"""
        live = {"https://example.org/a#X"}
        self.assertEqual(xml_fallback(BytesIO(xml), live), (live, {"urn:p:def": 1}))
