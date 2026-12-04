package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.formats.DLESyntaxDocumentFormat;
import org.semanticweb.owlapi.io.StreamDocumentTarget;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code ⊑ᵣ} — role inclusion, said rather than inferred.
 *
 * <p>When the super-property is also a class, {@code sub ⊑ super} has two readings and the
 * reader picks one by evidence gathered elsewhere in the document. Which one it picks is
 * not predictable from the line: adding {@code myPun ⊑ owl:topObjectProperty}, which says
 * nothing the document did not already imply, changed the last line from a class
 * subsumption to a sub-property axiom. The role reading could not be asked for at all, and
 * an ontology holding both axioms was written as the same line twice and read back as one.
 *
 * <p>The operator closes both. It is written only where it is needed, so a document with no
 * pun is unchanged.
 */
class RoleInclusionOperatorTest {

    private static final String NS = "http://example.org/r#";
    private static final String HEAD = "@prefix : <" + NS + ">\n";

    private IRI iri(String local) {
        return IRI.create(NS + local);
    }

    private OWLOntology parse(String document) throws Exception {
        return parseFull(HEAD + document);
    }

    private OWLOntology parseFull(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    /** The document without its header, which now documents the operator it mentions. */
    private String statements(OWLOntology ontology) throws Exception {
        StringBuilder out = new StringBuilder();
        for (String line : write(ontology).split("\n", -1)) {
            if (!line.startsWith("#")) out.append(line).append('\n');
        }
        return out.toString();
    }

    private String write(OWLOntology ontology) throws Exception {
        DLESyntaxDocumentFormat format = new DLESyntaxDocumentFormat();
        format.setDefaultPrefix(NS);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ontology.getOWLOntologyManager().saveOntology(ontology, format,
            new StreamDocumentTarget(out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** The document that motivates all of this: a pun established without a marker. */
    private static final String PUN =
        "myClass ⊑ ⊤\n"
        + "myPun ⊑ ⊤\n"
        + "∃myPun.⊤ ⊑ myClass\n"
        + "⊤ ⊑ ∀myPun.myClass\n";

    private boolean hasSubObjectProperty(OWLOntology o, String sub, String sup) {
        return o.axioms(AxiomType.SUB_OBJECT_PROPERTY).anyMatch(a ->
            a.getSubProperty().equals(a.getSubProperty().getObjectPropertiesInSignature()
                .iterator().next())
            && !a.getSubProperty().isAnonymous()
            && a.getSubProperty().getNamedProperty().getIRI().equals(iri(sub))
            && !a.getSuperProperty().isAnonymous()
            && a.getSuperProperty().getNamedProperty().getIRI().equals(iri(sup)));
    }

    private boolean hasSubClass(OWLOntology o, String sub, String sup) {
        return o.axioms(AxiomType.SUBCLASS_OF).anyMatch(a ->
            !a.getSubClass().isAnonymous() && !a.getSuperClass().isAnonymous()
            && a.getSubClass().asOWLClass().getIRI().equals(iri(sub))
            && a.getSuperClass().asOWLClass().getIRI().equals(iri(sup)));
    }

    // ── reading ─────────────────────────────────────────────────────────────

    @Test
    void theRoleReadingCanBeAskedForWhenTheSuperIsPunned() throws Exception {
        OWLOntology o = parse(PUN + "mySubPun ⊑ᵣ myPun\n");
        assertTrue(hasSubObjectProperty(o, "mySubPun", "myPun"),
            "⊑ᵣ states the role inclusion the symbolic form could not ask for");
        assertFalse(hasSubClass(o, "mySubPun", "myPun"),
            "and states only that one");
    }

    /**
     * The sub's kind is stated too, as the writer states it. Without that line the class
     * backstop produces the subsumption anyway and the test passes without exercising
     * anything; with it, the name is definitely a property and only the rule under test
     * can give the class reading back.
     */
    @Test
    void plainSubsumptionBesideTheSamePairIsTheClassReading() throws Exception {
        OWLOntology o = parse(PUN + "mySubPun ⊑ owl:topObjectProperty\n"
            + "mySubPun ⊑ myPun\nmySubPun ⊑ᵣ myPun\n");
        assertTrue(hasSubObjectProperty(o, "mySubPun", "myPun"), "the stated role inclusion");
        assertTrue(hasSubClass(o, "mySubPun", "myPun"),
            "and the class subsumption, which is all ⊑ is left to mean here");
    }

    /** Either order, because a document may put the two lines either way round. */
    @Test
    void theOrderOfTheTwoLinesDoesNotMatter() throws Exception {
        OWLOntology o = parse(PUN + "mySubPun ⊑ᵣ myPun\nmySubPun ⊑ myPun\n");
        assertTrue(hasSubObjectProperty(o, "mySubPun", "myPun"));
        assertTrue(hasSubClass(o, "mySubPun", "myPun"));
    }

    @Test
    void aDataPropertyInclusionIsSaidTheSameWay() throws Exception {
        OWLOntology o = parse("myPun ⊑ ⊤\nmyPun ⊑ owl:topDataProperty\nmySub ⊑ᵣ myPun\n");
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).anyMatch(a ->
            a.getSubProperty().asOWLDataProperty().getIRI().equals(iri("mySub"))),
            "role covers both hierarchies; the kind machinery picks which");
    }

    @Test
    void anAnnotationPropertyInclusionDoesToo() throws Exception {
        OWLOntology o = parse("ap range myClass\nbp range myClass\nap ⊑ᵣ bp\n");
        assertTrue(o.axioms(AxiomType.SUB_ANNOTATION_PROPERTY_OF).anyMatch(a ->
            a.getSubProperty().getIRI().equals(iri("ap"))
            && a.getSuperProperty().getIRI().equals(iri("bp"))));
    }

    @Test
    void anInverseSuperPropertyIsAccepted() throws Exception {
        OWLOntology o = parse("q ⊑ owl:topObjectProperty\np ⊑ᵣ q⁻\n");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).anyMatch(a ->
            a.getSuperProperty().isAnonymous()),
            "propertyExpr on both sides, as for every other role axiom");
    }

    /** A property below its own inverse is symmetry, whichever operator says it. */
    @Test
    void aPropertyBelowItsOwnInverseIsStillSymmetry() throws Exception {
        OWLOntology o = parse("r ⊑ owl:topObjectProperty\nr ⊑ᵣ r⁻\n");
        assertTrue(o.axioms(AxiomType.SYMMETRIC_OBJECT_PROPERTY).findAny().isPresent());
    }

    @Test
    void mixingTheTwoHierarchiesIsRefused() {
        Exception thrown = assertThrows(Exception.class, () -> parse(
            "d ⊑ owl:topDataProperty\no ⊑ owl:topObjectProperty\nd ⊑ᵣ o\n"));
        // Reported by the scan, which names both lines — better than anything the axiom
        // builder could say, because by then only the kinds are left, not where they
        // came from.
        assertTrue(thrown.getMessage().contains("role inclusion")
                && thrown.getMessage().contains("one kind"),
            () -> "should report the mixed hierarchy: " + thrown.getMessage());
    }

    // ── writing ─────────────────────────────────────────────────────────────

    @Test
    void theOperatorIsWrittenWhenTheSuperPropertyIsAlsoAClass() throws Exception {
        String text = write(parse(PUN + "mySubPun ⊑ᵣ myPun\n"));
        assertTrue(text.contains("mySubPun ⊑ᵣ myPun"),
            () -> "the pun needs the operator to survive:\n" + text);
    }

    @Test
    void aPlainSubsumptionIsWrittenWhenTheSuperPropertyIsNotAClass() throws Exception {
        OWLOntology o = parse("q ⊑ owl:topObjectProperty\np ⊑ᵣ q\n");
        String text = statements(o);
        assertTrue(text.contains("p ⊑ q"), () -> text);
        assertFalse(text.contains("⊑ᵣ"),
            () -> "no pun, so nothing to disambiguate and nothing should change:\n" + text);
    }

    /**
     * The round trip that used to lose an axiom.
     *
     * <p>An ontology holding both was written as two identical {@code mySubPun ⊑ myPun}
     * lines — one in the object-property block, one in the class block — and read back as
     * one axiom.
     */
    @Test
    void anOntologyHoldingBothAxiomsKeepsBoth() throws Exception {
        OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
        OWLDataFactory df = manager.getOWLDataFactory();
        OWLOntology source = manager.createOntology();
        OWLObjectProperty pun = df.getOWLObjectProperty(iri("myPun"));
        OWLObjectProperty sub = df.getOWLObjectProperty(iri("mySubPun"));
        manager.addAxiom(source, df.getOWLDeclarationAxiom(pun));
        manager.addAxiom(source, df.getOWLDeclarationAxiom(sub));
        manager.addAxiom(source, df.getOWLDeclarationAxiom(df.getOWLClass(iri("myPun"))));
        manager.addAxiom(source, df.getOWLDeclarationAxiom(df.getOWLClass(iri("mySubPun"))));
        manager.addAxiom(source, df.getOWLSubObjectPropertyOfAxiom(sub, pun));
        manager.addAxiom(source, df.getOWLSubClassOfAxiom(
            df.getOWLClass(iri("mySubPun")), df.getOWLClass(iri("myPun"))));

        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(write(source)), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());

        assertTrue(hasSubObjectProperty(result, "mySubPun", "myPun"),
            () -> "the role inclusion:\n" + writeQuietly(source));
        assertTrue(hasSubClass(result, "mySubPun", "myPun"),
            () -> "and the class subsumption:\n" + writeQuietly(source));
    }

    private String writeQuietly(OWLOntology ontology) {
        try {
            return write(ontology);
        } catch (Exception e) {
            return "<could not write: " + e + ">";
        }
    }

    /** A document with no pun must be byte-identical to what it was before. */
    @Test
    void anUnpunnedDocumentIsUnchanged() throws Exception {
        String document = "q ⊑ owl:topObjectProperty\np ⊑ q\nA ⊑ B\n";
        String once = write(parse(document));
        assertFalse(statements(parse(document)).contains("⊑ᵣ"), () -> once);
        assertEquals(once, write(parseFull(once)), "and it settles");
    }
}
