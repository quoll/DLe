package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.formats.DLESyntaxDocumentFormat;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A characteristic takes one argument, so the parentheses around it say nothing.
 *
 * <p>Manchester syntax writes {@code Characteristics: Transitive}, and {@code Trans parent}
 * is the same statement as {@code Trans(parent)}. Only the parenthesised form parsed (#44).
 *
 * <p>The grammar does not spell the parentheses at all now: {@code propertyExpr} already
 * admits them, so one alternative covers {@code Trans(p)}, {@code Trans p} and
 * {@code Trans (p)}, and {@code Parens} collapses the difference before the visitor sees
 * it. Input only — the writer still emits the parenthesised form, which is what the
 * textbook uses and keeps one spelling per axiom on output.
 */
class CharacteristicWithoutParenthesesTest {

    private static final String NS = "http://example.org/c#";
    private static final String HEAD =
        "@prefix : <" + NS + ">\n⊤ ⊑ ∀p.C\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(HEAD + document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    private String write(OWLOntology o) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        o.getOWLOntologyManager().saveOntology(o, new DLESyntaxDocumentFormat(),
            new org.semanticweb.owlapi.io.StreamDocumentTarget(out));
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Every keyword, in both the short and the full spelling, without parentheses. */
    @CsvSource({
        "Trans,        TransitiveObjectProperty",
        "Transitive,   TransitiveObjectProperty",
        "Func,         FunctionalObjectProperty",
        "Functional,   FunctionalObjectProperty",
        "Ref,          ReflexiveObjectProperty",
        "Reflexive,    ReflexiveObjectProperty",
        "Irref,        IrreflexiveObjectProperty",
        "Irreflexive,  IrreflexiveObjectProperty",
        "Sym,          SymmetricObjectProperty",
        "Symmetric,    SymmetricObjectProperty",
        "Asym,         AsymmetricObjectProperty",
        "Asymmetric,   AsymmetricObjectProperty",
    })
    @ParameterizedTest
    void theBareFormBuildsTheSameAxiom(String keyword, String rendered) throws Exception {
        OWLOntology bare = parse(keyword + " p\n");
        assertEquals(parse(keyword + "(p)\n").getLogicalAxioms(), bare.getLogicalAxioms(),
            () -> keyword + " p and " + keyword + "(p) must be the same statement");
        // And the right one — equality alone would hold if both produced nothing.
        assertTrue(bare.getLogicalAxioms().toString().contains(rendered),
            () -> keyword + " p built " + bare.getLogicalAxioms());
    }

    /** A space between the keyword and a parenthesised argument is still fine. */
    @ParameterizedTest
    @ValueSource(strings = {"Trans(p)", "Trans p", "Trans (p)", "Trans  ( p )"})
    void theSpacingDoesNotMatter(String statement) throws Exception {
        OWLOntology o = parse(statement + "\n");
        assertTrue(o.axioms(AxiomType.TRANSITIVE_OBJECT_PROPERTY).findAny().isPresent(),
            () -> statement + " built " + o.getLogicalAxioms());
    }

    /** An inverse is a property expression, and reaches the bare form unchanged. */
    @Test
    void anInverseWorksWithoutParenthesesToo() throws Exception {
        assertEquals(parse("Trans(p⁻)\n").getLogicalAxioms(),
            parse("Trans p⁻\n").getLogicalAxioms());
        assertTrue(parse("Trans p⁻\n").getLogicalAxioms().toString()
                .contains("ObjectInverseOf"));
    }

    /**
     * {@code Disj} keeps its parentheses: two or more operands, so they delimit a list
     * rather than decorate one name.
     */
    @Test
    void disjointnessStillNeedsItsParentheses() throws Exception {
        OWLOntology o = parse("⊤ ⊑ ∀q.C\nDisj(p, q)\n");
        assertTrue(o.axioms(AxiomType.DISJOINT_OBJECT_PROPERTIES).findAny().isPresent());
    }

    /**
     * Input only. One spelling per axiom on output, and it is the textbook one.
     *
     * <p>Prefix-agnostic: the ontology is built through the parser but written through a
     * manager that binds no default prefix, so the writer coins one of its own.
     */
    @Test
    void theWriterStillEmitsParentheses() throws Exception {
        String written = statementsOf(write(parse("Transitive p\nSymmetric p\n")));
        assertTrue(written.contains("Transitive("), written);
        assertTrue(written.contains("Symmetric("), written);
        assertFalse(written.matches("(?s).*Transitive\\s+[^(\\s].*"),
            () -> "bare form written: " + written);
    }

    /**
     * A keyword is still an entity name, which it has always been — the grammar puts
     * these words in {@code name} on purpose, so an ontology may have a class called
     * {@code Trans}.
     *
     * <p>Worth pinning here rather than assuming: dropping the parentheses made
     * {@code TRANS propertyExpr} looser, and a looser alternative is exactly what could
     * swallow {@code Trans ⊑ C} and turn a class subsumption into a characteristic.
     */
    @Test
    void aKeywordIsStillUsableAsAClassName() throws Exception {
        OWLOntology o = parse("Trans ⊑ C\n");
        assertTrue(o.containsClassInSignature(IRI.create(NS + "Trans")),
            () -> "Trans ⊑ C must stay a class subsumption: " + o.getLogicalAxioms());
        assertFalse(o.axioms(AxiomType.TRANSITIVE_OBJECT_PROPERTY).findAny().isPresent());
    }

    /** Only the statements, so the header's prose cannot satisfy a contains() check. */
    private static String statementsOf(String document) {
        StringBuilder out = new StringBuilder();
        for (String line : document.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("@")) {
                out.append(trimmed).append('\n');
            }
        }
        return out.toString();
    }
}
