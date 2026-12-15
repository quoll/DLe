package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A predicate filler does not block a kind travelling a sub-property edge.
 *
 * <p>{@code ∃p.somePredicate} records object evidence against {@code p} because the filler
 * parses as a class, and a predicate says nothing about the kind of the role in front of
 * it. {@code reportKindConflicts} discounted that from the start and the kind-group loop
 * learned to in #86 — propagation did not, so a kind that should have travelled down a
 * sub-property edge was blocked by the one finding that is not evidence of anything (#88).
 *
 * <p>Only reachable when the property has no kind evidence of its own: a range settles it
 * before propagation is asked, which is why `foundation-rdf.dle` never showed this.
 */
class PredicateFillerPropagationTest {

    private static final String NS = "http://example.org/f#";
    private static final String HEAD =
        "@prefix : <" + NS + ">\npred(v) ≝ bound(v)\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(HEAD + document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    private boolean isData(OWLOntology o, String local) {
        return o.containsDataPropertyInSignature(IRI.create(NS + local));
    }

    /** #88 as filed: the kind travels down, from the stated super to the sub. */
    @Test
    void aKindTravelsDownPastAPredicateFiller() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "Field ⊑ ⊤\n"
            + "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "X ≡ ∃live.pred\n"));
        assertTrue(isData(o, "live"), () -> o.getLogicalAxioms().toString());
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent());
    }

    /** And up, from the sub to the super — the same guard, the other direction. */
    @Test
    void aKindTravelsUpPastAPredicateFiller() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "⊤ ⊑ ∀live.xsd:string\n"
            + "live ⊑ Field\n"
            + "X ≡ ∃Field.pred\n"));
        assertTrue(isData(o, "Field"), () -> o.getLogicalAxioms().toString());
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent());
    }

    /**
     * The exemption is for a predicate filler and nothing else. A real class filler is
     * real object evidence, and a sub-property axiom across the two hierarchies is a
     * document OWL cannot express — still reported, not quietly resolved.
     */
    @Test
    void aRealClassFillerStillBlocksAndIsReported() {
        DLESemanticException thrown = assertThrows(DLESemanticException.class, () -> parse(
            "SomeClass ⊑ ⊤\n"
            + "Field ⊑ ⊤\n"
            + "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "X ≡ ∃live.SomeClass\n"));
        assertTrue(thrown.getMessage().contains("live"), thrown.getMessage());
    }

    /**
     * Per finding, not per name. A predicate filler on one line must not excuse genuine
     * object evidence on another — that is the fault the by-line map exists to prevent.
     */
    @Test
    void genuineEvidenceElsewhereIsStillEvidence() {
        assertThrows(DLESemanticException.class, () -> parse(
            "SomeClass ⊑ ⊤\n"
            + "Field ⊑ ⊤\n"
            + "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "X ≡ ∃live.pred\n"
            + "Y ≡ ∃live.SomeClass\n"),
            "the class filler on the last line is evidence, whatever the line above says");
    }

    /** The boundary this used to have: a range of its own settled it before propagation. */
    @Test
    void aPropertyWithItsOwnRangeWasNeverAffected() throws Exception {
        OWLOntology o = parse(
            "⊤ ⊑ ∀live.xsd:string\n"
            + "Field ⊑ ⊤\n"
            + "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "X ≡ ∃live.pred\n");
        assertTrue(isData(o, "live"));
    }

    /** The `⊑ᵣ` spelling reached the same answer through #86; both do now. */
    @Test
    void bothSpellingsOfTheEdgeAgree() throws Exception {
        String body = "Field ⊑ ⊤\nField ⊑ owl:topDataProperty\nX ≡ ∃live.pred\n";
        assertEquals(parse(body + "live ⊑ᵣ Field\n").getLogicalAxioms(),
            parse(body + "live ⊑ Field\n").getLogicalAxioms());
    }
}
