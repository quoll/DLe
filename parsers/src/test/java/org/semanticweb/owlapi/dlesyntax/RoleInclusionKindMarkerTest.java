package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code p ⊑ᵣ owl:topDataProperty} states a kind, exactly as {@code ⊑} does.
 *
 * <p>The marker is written with this operator precisely when the name is also a class,
 * where {@code ⊑} would read as a class subsumption — so for a pun it is the only spelling
 * available. Read as an ordinary role inclusion it built a kind group containing
 * {@code owl:topDataProperty}, a name nothing records a kind for, so the group settled
 * nothing and the property fell to the object default. The one line stating the kind
 * outright was the one line that did not reach it.
 *
 * <p>The cost was a round trip that changed meaning: {@code ObjectPropertyDomain} became
 * {@code DataPropertyDomain} on the way back, which moves the property between two
 * hierarchies OWL keeps apart.
 */
class RoleInclusionKindMarkerTest {

    private static final String NS = "http://example.org/k#";
    private static final String MM = "http://m.org/";
    private static final String HEAD =
        "@prefix : <" + NS + ">\n@prefix mm: <" + MM + ">\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(HEAD + document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    /** The shape vocab-rdf.dle has: a class, a domain idiom, and the marker. */
    private static final String PUN =
        "mm:Field ⊑ ⊤\n∃mm:Field.⊤ ⊑ Obj\n";

    @Test
    void theDataMarkerIsHonouredOnAPun() throws Exception {
        OWLOntology o = parse(PUN + "mm:Field ⊑ᵣ owl:topDataProperty\n");
        assertTrue(o.containsDataPropertyInSignature(IRI.create(MM + "Field")));
        assertFalse(o.containsObjectPropertyInSignature(IRI.create(MM + "Field")),
            "the document says which kind it is, so nothing should default it");
        assertTrue(o.axioms(AxiomType.DATA_PROPERTY_DOMAIN).findAny().isPresent(),
            "and the domain idiom lands in the hierarchy the marker named");
        assertFalse(o.axioms(AxiomType.OBJECT_PROPERTY_DOMAIN).findAny().isPresent());
    }

    @Test
    void theObjectMarkerIsHonouredToo() throws Exception {
        OWLOntology o = parse(PUN + "mm:Field ⊑ᵣ owl:topObjectProperty\n");
        assertTrue(o.containsObjectPropertyInSignature(IRI.create(MM + "Field")));
        assertTrue(o.axioms(AxiomType.OBJECT_PROPERTY_DOMAIN).findAny().isPresent());
    }

    /** The two spellings are one statement, and the pun is why only one is available. */
    @Test
    void itAgreesWithThePlainSpelling() throws Exception {
        OWLOntology viaRole = parse("∃mm:Field.⊤ ⊑ Obj\nmm:Field ⊑ᵣ owl:topDataProperty\n");
        OWLOntology viaPlain = parse("∃mm:Field.⊤ ⊑ Obj\nmm:Field ⊑ owl:topDataProperty\n");
        assertEquals(viaPlain.getLogicalAxioms(), viaRole.getLogicalAxioms());
    }

    /**
     * A marker is not an axiom. It parses as a sub-property axiom and is removed after the
     * parse, leaving the declaration it means — see removeImplicitKindAxioms. Keeping it
     * would make a round trip gain an axiom, which is why §6.1 wanted a marker and not a
     * subsumption.
     */
    @Test
    void theMarkerLeavesNoSubPropertyAxiomBehind() throws Exception {
        OWLOntology o = parse(PUN + "mm:Field ⊑ᵣ owl:topDataProperty\n");
        assertFalse(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent());
        assertFalse(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            "and certainly not an object one, which is what it used to leave");
    }

    /** Only the top properties are markers; every other super is a real inclusion. */
    @Test
    void anOrdinaryRoleInclusionIsStillOne() throws Exception {
        OWLOntology o = parse(
            "mm:Field ⊑ ⊤\nmm:Field ⊑ owl:topDataProperty\nsub ⊑ᵣ mm:Field\n");
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent());
        assertTrue(o.containsDataPropertyInSignature(IRI.create(NS + "sub")));
    }

    /**
     * An inverse on the left is not a kind statement about a name — {@code r⁻ ⊑ᵣ top}
     * says something about an expression — so it stays the inclusion it parses as,
     * exactly as the {@code ⊑} path requires a bare name.
     *
     * <p>Checked through what it costs rather than through the inclusion, which survives
     * either way: marking {@code r} an explicit role puts it in {@code explicitRole}, and
     * that is what makes {@code r ⊑ ⊤} the class half of a pun and consumes it. The
     * author wrote {@code SubClassOf(r owl:Thing)} and it would silently disappear — the
     * failure removeImplicitKindAxioms' neighbours warn about.
     */
    @Test
    void anInverseOnTheLeftIsNotAMarker() throws Exception {
        OWLOntology o = parse("r ⊑ ⊤\n∃r.⊤ ⊑ Obj\nr⁻ ⊑ᵣ owl:topObjectProperty\n");
        assertTrue(o.axioms(AxiomType.SUBCLASS_OF).anyMatch(a ->
                !a.getSubClass().isAnonymous()
                && a.getSubClass().asOWLClass().getIRI().equals(IRI.create(NS + "r"))
                && a.getSuperClass().isOWLThing()),
            "r ⊑ ⊤ is the author's axiom, not a pun marker to consume");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            "and the line itself is still the role inclusion it parses as");
    }

    /** Order must not matter: the marker is below everything that reads it. */
    @Test
    void theMarkerMayComeLast() throws Exception {
        OWLOntology o = parse(
            "mm:Field ⊑ ⊤\n"
            + "live ⊑ᵣ mm:Field\n"
            + "∃mm:Field.⊤ ⊑ Obj\n"
            + "mm:Field ⊑ᵣ owl:topDataProperty\n");
        assertTrue(o.containsDataPropertyInSignature(IRI.create(MM + "Field")));
        assertTrue(o.containsDataPropertyInSignature(IRI.create(NS + "live")),
            "and the kind reaches the sub-property through the inclusion");
    }
}
