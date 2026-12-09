package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A predicate filler is not evidence of the kind of the role in front of it.
 *
 * <p>{@code ∃p.somePredicate} parses as an ordinary restriction, so the filler looks like a
 * class and records object evidence against {@code p}. {@code reportKindConflicts} has
 * always discounted that evidence; the loop that judges {@code ⊑ᵣ} and {@code ≡} groups did
 * not, so {@code p ⊑ᵣ q} rejected documents that {@code p ⊑ q} accepted — with a diagnostic
 * naming a line whose only fault was mentioning a predicate.
 *
 * <p>What makes this safe is that nothing is guessed: a predicate is declared, by {@code ≝}
 * or by a multi-role reference whose comma is unambiguous. The lower-case heuristic that
 * once stood in for that caused #37 and #27 and is gone.
 */
class PredicateFillerKindGroupTest {

    private static final String NS = "http://example.org/p#";
    private static final String HEAD =
        "@prefix : <" + NS + ">\n"
        + "Field ⊑ ⊤\n"
        + "Field ⊑ owl:topDataProperty\n"
        + "hasStart(v) ≝ bound(v)\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(HEAD + document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    private IRI iri(String local) {
        return IRI.create(NS + local);
    }

    @Test
    void aRoleInclusionSurvivesAPredicateFillerOnTheSameProperty() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "live ⊑ᵣ Field\n"
            + "HasLiveStart ≡ ∃live.hasStart\n"));
        assertTrue(o.containsDataPropertyInSignature(iri("live")),
            "the predicate says nothing, so the data evidence from Field stands alone");
        assertFalse(o.containsObjectPropertyInSignature(iri("live")));
    }

    /** The same loop judges {@code ≡} between properties, so it has the same fault. */
    @Test
    void aPropertyEquivalenceSurvivesItToo() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "live ⊑ᵣ Field\n"
            + "alsoLive ≡ live\n"
            + "HasLiveStart ≡ ∃alsoLive.hasStart\n"));
        assertTrue(o.containsDataPropertyInSignature(iri("alsoLive")));
    }

    /** Order must not matter: the predicate is declared below the line that uses it. */
    @Test
    void theDeclarationMayComeAfterTheUse() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "live ⊑ᵣ Field\n"
            + "HasLiveEnd ≡ ∃live.hasEnd\n"
            + "hasEnd(v) ≝ bound(v)\n"));
        assertTrue(o.containsDataPropertyInSignature(iri("live")));
    }

    /** The multi-role spelling is the same statement and must agree. */
    @Test
    void theMultiRoleSpellingAgrees() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "live ⊑ᵣ Field\n"
            + "ends(a,b) ≝ a < b\n"
            + "Ordered ≡ ∃live,live.ends\n"));
        assertTrue(o.containsDataPropertyInSignature(iri("live")));
    }

    /**
     * The exemption is per finding. A real class filler on another line is still evidence,
     * and still conflicts — discounting the whole name would hide genuine faults, which is
     * the fault the by-line map was introduced to fix.
     */
    @Test
    void aGenuineConflictIsStillReported() {
        DLESemanticException thrown = assertThrows(DLESemanticException.class, () -> parse(
            "live ⊑ᵣ Field\n"
            + "HasLiveStart ≡ ∃live.hasStart\n"
            + "Reached ≡ ∃live.SomeClass\n"
            + "SomeClass ⊑ ⊤\n"));
        // Pinned to the kind-group diagnostic about live, not merely to some failure: an
        // over-broad exemption lets the class filler through and the error that surfaces is
        // a different one, about the filler.
        assertTrue(thrown.getMessage().contains("live")
                && thrown.getMessage().contains("properties of one kind"),
            thrown.getMessage());
    }

    /** And a plain class filler alone, with no predicate in sight, still conflicts. */
    @Test
    void aClassFillerAloneStillConflicts() {
        assertThrows(DLESemanticException.class, () -> parse(
            "live ⊑ᵣ Field\n"
            + "Reached ≡ ∃live.SomeClass\n"
            + "SomeClass ⊑ ⊤\n"));
    }

    /**
     * The two spellings agree once the document says what kind {@code live} is by any
     * means of its own — here a datatype range, which is how {@code foundation-rdf.dle}
     * writes it. Before this change the role inclusion rejected the document and the plain
     * subsumption accepted it.
     *
     * <p>Without that range the plain spelling still fails, for a different reason and in a
     * different place: the kind a sub-property inherits from its super-property does not
     * dislodge the object classification the filler already wrote into
     * {@code objectPropertyNames}, which is a set the findings exemption does not reach.
     * That is untouched here — a plain subsumption forms no kind group — and is filed
     * separately.
     */
    @Test
    void itAgreesWithThePlainSubsumptionSpelling() throws Exception {
        String range = "⊤ ⊑ ∀live.xsd:string\n";
        OWLOntology viaRole = parse(range + "live ⊑ᵣ Field\nX ≡ ∃live.hasStart\n");
        OWLOntology viaPlain = parse(range + "live ⊑ Field\nX ≡ ∃live.hasStart\n");
        assertTrue(viaRole.containsDataPropertyInSignature(iri("live")));
        assertTrue(viaPlain.containsDataPropertyInSignature(iri("live")));
    }
}
