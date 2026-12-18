package org.semanticweb.owlapi.dlesyntax;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * First-pass visitor that scans a DLE parse tree to determine which names are
 * used as object properties and which as data properties.
 *
 * <p>A name that appears as the role in a restriction (∃r.C, ∀r.C, ≤n r.C) is
 * classified as a property.  If the filler is an XSD/RDF datatype name or a
 * one-of containing literals, it is classified as a data property; otherwise
 * as an object property.  After scanning, {@link #propagatePropertyTypes()}
 * propagates these classifications through sub-property axioms (A ⊑ B where A
 * is known to be a property implies B is also a property of the same kind).
 */
class EntityTypeScanner extends DLESyntaxBaseVisitor<Void> {

    private final Set<String> objectPropertyNames = new HashSet<>();
    private final Set<String> dataPropertyNames   = new HashSet<>();
    private final Set<String> predicateNames       = new HashSet<>();

    // Sub-property pairs collected from simple A ⊑ B axioms (both bare names).
    // Used by propagatePropertyTypes() to spread type info transitively.
    // Multimap: each sub can have multiple supers (SNOMED-CT dual-hierarchy).
    private final Map<String, Set<String>> subPropertyPairs = new HashMap<>();

    // Names that are definitively known to be classes (from restriction filler positions
    // or complex-expression subclass/equiv contexts).  Role propagation will not cross
    // these nodes, preventing the attribute hierarchy from bleeding into the concept hierarchy.
    private final Set<String> mustBeClass = new HashSet<>();
    /**
     * Names the document defines as datatypes, by {@code Code ≡ [xsd:string ⊓ […]]}.
     *
     * <p>The built-in list cannot know about these, so a document's own datatype was taken
     * for a class and every data property ranged on it became an object property — the
     * datatype flipping too. A definition is the strongest possible statement that a name is
     * a datatype, and it outranks both the list and the case convention.
     */
    private final Set<String> datatypeNames = new HashSet<>();

    /**
     * Datatype IRIs the documents this one imports declare.
     *
     * <p>Held by IRI rather than by name, because an import knows nothing of the
     * prefixes this document binds: the same datatype may be {@code graphlake:dt}
     * here and {@code gl:dt} there. Consulted after a name is resolved.
     */
    private Set<String> importedDatatypeIris = java.util.Collections.emptySet();

    /** Tells the scan what the imports declare, before it starts. */
    void useImportedDatatypes(Set<String> iris) {
        importedDatatypeIris = iris;
    }
    /**
     * Names tied together by an equivalence, as groups.
     *
     * <p>Resolved in {@link #propagatePropertyTypes()} rather than as each statement is
     * visited, because the evidence that settles a group's kind may appear anywhere in the
     * document — including below the equivalence. Classifying on sight would make the answer
     * depend on statement order, which is the defect filed as #27.
     */
    private final List<KindGroup> sameKindGroups = new ArrayList<>();

    /**
     * Names that must all be the same kind of role, and the construct that says so.
     *
     * <p>Two constructs tie a kind together: an equivalence, and a disjointness. The label
     * is carried because the diagnostic names it, and a disjointness reported as "this
     * equivalence" sends the author to the wrong rule.
     */
    private static final class KindGroup {
        private final String construct;
        private final Set<String> names;

        KindGroup(String construct, Collection<String> names) {
            this.construct = construct;
            this.names = new LinkedHashSet<>(names);
        }
    }
    /**
     * What the document says about each name's kind, and how firmly.
     *
     * <p>One store, replacing a pair of line maps per kind plus the membership sets that
     * mixed evidence with guesses. See {@link Findings} for why that distinction has to be
     * in the representation rather than remembered at each use.
     */
    private final Findings findings = new Findings();
    /**
     * The filler name that supplied each piece of object evidence, where there was one.
     *
     * <p>Resolved when the conflict is checked, not when the evidence is recorded, because
     * a named filler may turn out to be a <em>predicate</em> — `∃a.greaterThan` — and a
     * predicate says nothing about the kind of the role in front of it. Whether a name is a
     * predicate is only known once the whole document has been scanned, and depending on
     * where the `≝` line happened to sit would make the answer depend on document order.
     */
    private final Map<String, String> objectEvidenceFiller = new LinkedHashMap<>();

    /**
     * Which line each name's object evidence came from a filler on, and which filler.
     *
     * <p>{@link #objectEvidenceFiller} keeps one filler per name, and the conflict rule used
     * it to skip the *whole* conflict for that name. So an unrelated, genuine conflict
     * elsewhere in the document was suppressed whenever the name's first recorded filler
     * happened to be a predicate — and the diagnostic that did surface blamed the filler for
     * a clash two lines away, which is precisely the failure this area's comments say the
     * design avoids. The exemption has to be per finding, so it is keyed by line.
     */
    private final Map<String, Map<Integer, String>> objectEvidenceFillerByLine =
        new LinkedHashMap<>();

    // Roles the document states outright, via `X ⊑ owl:topObjectProperty` or
    // `X ⊑ owl:topDataProperty`, for the case inference cannot reach: a name whose kind
    // nothing in the document implies. Paired with `X ⊑ ⊤` — which lands in mustBeClass
    // like any other class use — it marks a pun.
    private final Set<String> explicitRole  = new HashSet<>();
    /**
     * The {@code sub ⊑ᵣ super} pairs, by name, as {@code sub + '\u0000' + super}.
     *
     * <p>Read in pass 2. A document that states the role inclusion has disambiguated
     * itself, so a plain {@code sub ⊑ super} beside it is the other reading — the class
     * one. Collected here rather than as pass 2 goes along, because the two lines may be
     * written in either order and the answer must not depend on which came first.
     */
    private final Set<String> roleInclusionPairs = new HashSet<>();

    /** {@code ⊑ᵣ} positions, classified after the whole document has been seen. */
    private final List<DLESyntaxParser.PropertyExprContext> roleInclusionPositions =
        new ArrayList<>();



    /**
     * Names the document uses as annotation properties.
     *
     * <p>The third kind had findings but no set, and the sets are what the visitor is handed
     * — so the annotation kind could produce an error and never a classification, and the
     * object *default* beat it. {@code Func(x)} beside {@code @ann C x "v"} declared x as
     * both a functional object property and an annotation property, which OWL 2 DL forbids,
     * at exit 0.
     *
     * <p>Populated from the three positions that name one: {@code @ann}'s property, and the
     * subjects of {@code domain} and {@code range}, which in DLe are the annotation-property
     * forms. Cleared of any name with firmer object or data evidence, so a genuine
     * contradiction is still reported as one rather than resolved here.
     */
    private final Set<String> annotationPropertyNames = new LinkedHashSet<>();

    /**
     * Namespaces a document may use without declaring them.
     *
     * <p>The file header has always said these are implicitly declared, and they were
     * not — in either implementation. Rather than retract the claim, the prefix is
     * registered the first time a name actually uses it. A document that never
     * mentions one neither needs a declaration nor gains one on the way out, because
     * the writer emits the prefixes the reader ended up holding.
     *
     * <p>Shared with {@link DLESyntaxAxiomVisitor}: the two passes keep separate
     * prefix maps and must agree about what a name resolves to.
     *
     * <p>These two and no others: the header names exactly this pair beyond the four
     * — owl, rdfs, rdf, xsd — that the prefix maps have always been seeded with.
     * Anything else is still a document\u0027s own business to declare.
     */
    static final Map<String, String> WELL_KNOWN_PREFIXES = Map.of(
        "skos:",    "http://www.w3.org/2004/02/skos/core#",
        // Slash-terminated, unlike every other namespace here: dcterms:creator is
        // http://purl.org/dc/terms/creator, with no separator of its own to add.
        "dcterms:", "http://purl.org/dc/terms/");

    // Prefix map, needed only to resolve the kind statements.  Recognising them by
    // spelling is not sound: a document may bind the OWL namespace to some other prefix,
    // in which case the statement is missed, and it may bind `owl:` to some other
    // namespace, in which case an ordinary subsumption is wrongly taken for a statement
    // and the axiom destroyed.  Seeded with the same defaults as the axiom visitor.
    private final Map<String, String> prefixes = new HashMap<String, String>() {{
        put("owl:",  OWL_NS);
        put("rdf:",  "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        put("rdfs:", "http://www.w3.org/2000/01/rdf-schema#");
        put("xsd:",  "http://www.w3.org/2001/XMLSchema#");
        put("xml:",  "http://www.w3.org/XML/1998/namespace");
    }};

    /**
     * The name after {@code ^^} is a datatype, whatever else the document does with it.
     *
     * <p>Nothing recorded it, so the grammar's {@code ^^ name} accepted any name at all and
     * the entity was silently retyped: {@code (a,"x"^^A):d} beside {@code A ⊑ B} declared
     * {@code A} as a class *and* a datatype, which OWL 2 DL forbids — the two IRI sets are
     * disjoint — at exit 0 with no sign anything was wrong.
     *
     * <p>Recorded for both spellings that take one, so the ordinary literal and an annotation
     * value cannot disagree.
     */
    /** The namespace a prefix declaration names, written as an IRI or as a quoted string. */
    static String namespaceOf(DLESyntaxParser.PrefixDeclContext ctx) {
        String text = ctx.IRI() != null ? ctx.IRI().getText() : ctx.STRING().getText();
        return text.substring(1, text.length() - 1);
    }

    @Override
    public Void visitStringLiteral(DLESyntaxParser.StringLiteralContext ctx) {
        recordDatatypePosition(ctx.name());
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnnotationString(DLESyntaxParser.AnnotationStringContext ctx) {
        recordDatatypePosition(ctx.name());
        return visitChildren(ctx);
    }

    private void recordDatatypePosition(@Nullable DLESyntaxParser.NameContext nameCtx) {
        if (nameCtx == null) return;
        String name = nameCtx.getText();
        datatypeNames.add(name);
        findings.record(name, Findings.Kind.DATATYPE, Findings.Certainty.POSITIONAL,
            nameCtx.start.getLine());
    }

    @Override
    public Void visitPrefixDecl(DLESyntaxParser.PrefixDeclContext ctx) {
        String label = ctx.PNAME_NS().getText();
        prefixes.put(label.endsWith(":") ? label : label + ":", namespaceOf(ctx));
        return null;
    }

    // Where each name was first used as an inverse role (r⁻). Only needed to
    // report a location if that name also turns out to be a data property:
    // inverting a data property is not expressible in OWL. See validate().
    private final Map<String, DLESyntaxParser.PropertyExprContext> invertedRoleUse =
        new LinkedHashMap<>();

    // Inverse roles whose filler is a datatype. This is the conflict outright,
    // and it has to be recorded separately: an inverse role is classified as an
    // object property, so the datatype evidence never reaches dataPropertyNames.
    private final Map<String, DLESyntaxParser.PropertyExprContext> datatypeFilledInverse =
        new LinkedHashMap<>();

    Set<String> getObjectPropertyNames() { return objectPropertyNames; }
    Set<String> getDataPropertyNames()   { return dataPropertyNames; }
    Set<String> getPredicateNames()      { return predicateNames; }
    /** Names the document states are roles, via {@code X ⊑ owl:topObjectProperty}. */
    Set<String> getRoleInclusionPairs()  { return roleInclusionPairs; }
    Set<String> getAnnotationPropertyNames() { return annotationPropertyNames; }
    Set<String> getDatatypeNames()       { return datatypeNames; }

    /**
     * Names that are a role <em>and</em> a class — the puns.
     *
     * <p>Must be called after {@link #propagatePropertyTypes()}. A name qualifies when it is
     * classified as a role and there is class evidence for it: either the document said so
     * with {@code X ⊑ ⊤}, or it was used somewhere only a class can go.
     *
     * <p>The axiom visitor needs this because a name resolves to one kind, while a pun is one
     * kind in one position and the other in another. Knowing which names are punned lets a
     * class position take the class reading instead of failing.
     */
    Set<String> getPunnedNames() {
        Set<String> punned = new HashSet<>();
        for (String name : objectPropertyNames) {
            if (mustBeClass.contains(name)) punned.add(name);
        }
        for (String name : dataPropertyNames) {
            if (mustBeClass.contains(name)) punned.add(name);
        }
        return punned;
    }

    // ── Restriction contexts ─────────────────────────────────────────────────

    @Override
    public Void visitImplicitSomeValuesFrom(DLESyntaxParser.ImplicitSomeValuesFromContext ctx) {
        classifyRestriction(ctx.propertyExpr(), ctx.primary());
        return visitChildren(ctx);
    }

    @Override
    public Void visitPredicateDefinition(DLESyntaxParser.PredicateDefinitionContext ctx) {
        // name(0) is the predicate name; name(1..n) are variable names, not entities.
        predicateNames.add(ctx.name(0).getText());
        return null;
    }

    @Override
    public Void visitMultiRoleSomeValuesFrom(DLESyntaxParser.MultiRoleSomeValuesFromContext ctx) {
        ctx.propertyExpr().forEach(pe -> classifyProp(pe, false));
        predicateNames.add(Parens.predicateName(ctx.predicateRef()));
        return null;
    }

    @Override
    public Void visitMultiRoleAllValuesFrom(DLESyntaxParser.MultiRoleAllValuesFromContext ctx) {
        ctx.propertyExpr().forEach(pe -> classifyProp(pe, false));
        predicateNames.add(Parens.predicateName(ctx.predicateRef()));
        return null;
    }

    @Override
    public Void visitSomeValuesFrom(DLESyntaxParser.SomeValuesFromContext ctx) {
        classifyRestriction(ctx.propertyExpr(), ctx.primary());
        return visitChildren(ctx);
    }

    @Override
    public Void visitAllValuesFrom(DLESyntaxParser.AllValuesFromContext ctx) {
        classifyRestriction(ctx.propertyExpr(), ctx.primary());
        return visitChildren(ctx);
    }

    @Override
    public Void visitCardinalityRestriction(DLESyntaxParser.CardinalityRestrictionContext ctx) {
        classifyRestriction(ctx.propertyExpr(), ctx.primary());
        return visitChildren(ctx);
    }

    @Override
    public Void visitUnqualifiedCardinalityRestriction(DLESyntaxParser.UnqualifiedCardinalityRestrictionContext ctx) {
        // No filler to inspect; default to object property (propagation will correct if already known as data).
        classifyProp(ctx.propertyExpr(), false);
        return visitChildren(ctx);
    }

    @Override
    public Void visitFunctionalPropertyAxiom(DLESyntaxParser.FunctionalPropertyAxiomContext ctx) {
        classifyFromClassExpr(ctx.propertyExpr(), ctx.classExpr());
        return visitChildren(ctx);
    }

    // ── Annotation properties, the third kind ────────────────────────────────
    //
    // `@label`, `@doc`, `@db` and `@storage` name no property — each is a fixed rdfs: one —
    // so only these three forms put a document's own name in the annotation position.

    @Override
    public Void visitAnnAnnotation(DLESyntaxParser.AnnAnnotationContext ctx) {
        markAnnotationProperty(ctx.name(1).getText(), ctx.start.getLine());
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnnPropDomainAxiom(DLESyntaxParser.AnnPropDomainAxiomContext ctx) {
        markAnnotationProperty(ctx.name(0).getText(), ctx.start.getLine());
        return visitChildren(ctx);
    }

    @Override
    public Void visitAnnPropRangeAxiom(DLESyntaxParser.AnnPropRangeAxiomContext ctx) {
        markAnnotationProperty(ctx.name(0).getText(), ctx.start.getLine());
        return visitChildren(ctx);
    }

    /**
     * The firmest object or data finding for a name that is not merely a guess.
     *
     * <p>{@code firmestOf} would hand back the guess, since GUESSED outranks DEFAULTED, and
     * the guess is the one tier that says nothing about how the name is used.
     */
    @Nullable
    private Findings.Finding roleFindingOtherThanAGuess(String name) {
        Findings.Finding best = null;
        for (Findings.Finding f : findings.of(name)) {
            if (f.kind != Findings.Kind.OBJECT_PROPERTY
                    && f.kind != Findings.Kind.DATA_PROPERTY) {
                continue;
            }
            if (f.certainty == Findings.Certainty.GUESSED) continue;
            if (best == null || f.certainty.compareTo(best.certainty) > 0) best = f;
        }
        return best;
    }

    /** Pairs the set with its finding, so the two cannot drift. */
    private void markAnnotationProperty(String name, int line) {
        annotationPropertyNames.add(name);
        findings.record(name, Findings.Kind.ANNOTATION_PROPERTY,
            Findings.Certainty.POSITIONAL, line);
    }

    // ── Textbook role axiom syntax ───────────────────────────────────────────
    //
    // Trans, Ref, Irref, Sym and Asym are defined for object properties only, so each is a
    // position only one kind can occupy — POSITIONAL evidence rather than a guess.

    @Override public Void visitTransitiveRoleAxiom(DLESyntaxParser.TransitiveRoleAxiomContext ctx)   { objectOnlyCharacteristic("Trans", ctx.propertyExpr(), ctx.start.getLine()); return visitChildren(ctx); }
    @Override public Void visitFunctionalRoleAxiom(DLESyntaxParser.FunctionalRoleAxiomContext ctx)   { classifyUnknownRole(PropertyExprs.coreNameText(ctx.propertyExpr())); return visitChildren(ctx); }
    @Override public Void visitReflexiveRoleAxiom(DLESyntaxParser.ReflexiveRoleAxiomContext ctx)     { objectOnlyCharacteristic("Ref", ctx.propertyExpr(), ctx.start.getLine()); return visitChildren(ctx); }
    @Override public Void visitIrreflexiveRoleAxiom(DLESyntaxParser.IrreflexiveRoleAxiomContext ctx) { objectOnlyCharacteristic("Irref", ctx.propertyExpr(), ctx.start.getLine()); return visitChildren(ctx); }
    @Override public Void visitSymmetricRoleAxiom(DLESyntaxParser.SymmetricRoleAxiomContext ctx)     { objectOnlyCharacteristic("Sym", ctx.propertyExpr(), ctx.start.getLine()); return visitChildren(ctx); }
    @Override public Void visitAsymmetricRoleAxiom(DLESyntaxParser.AsymmetricRoleAxiomContext ctx)   { objectOnlyCharacteristic("Asym", ctx.propertyExpr(), ctx.start.getLine()); return visitChildren(ctx); }
    /**
     * Disjointness says "roles", and says they are all the same kind of role.
     *
     * <p>OWL has {@code DisjointObjectProperties} and {@code DisjointDataProperties} and
     * nothing that mixes them, so evidence on any member settles every member — exactly as
     * for an equivalence. Without the group, `Disj(d, e)` with `e` a stated data property was
     * *refused*: `d` fell to the object default and then clashed with its own partner, so a
     * sound document was rejected and the message blamed the line that was right.
     */
    @Override public Void visitDisjointRoleAxiom(DLESyntaxParser.DisjointRoleAxiomContext ctx) {
        List<String> members = ctx.propertyExpr().stream()
            .map(PropertyExprs::coreNameText)
            .collect(Collectors.toList());
        members.forEach(this::classifyUnknownRole);
        if (members.size() > 1) sameKindGroups.add(new KindGroup("disjointness", members));
        return visitChildren(ctx);
    }

    // Classifies a role as object property only if not already established as data.
    // Func(p) and Disj(p,q) are syntactically ambiguous — they apply to both data
    // and object properties.  This avoids overwriting a definitive data classification.
    /**
     * Whether a filler is {@code ⊤} or {@code ⊥}, which name a top or bottom in both
     * universes and so pin neither kind.
     *
     * <p>Strictly {@code ⊤} is the top *concept* and {@code rdfs:Literal} the top data range,
     * and DLe is forgiving about that on input: {@code ∃d.⊤} is a common and readable way to
     * say "has some value", so the filler is read as whichever top the property's kind calls
     * for and is evidence of neither.
     *
     * <p>{@code ⊥} goes with it. It was object-only, so {@code ⊤ ⊑ ∀d.⊥} — "d has no values",
     * which is a real thing to state — was refused with a kind conflict against the very
     * document that said `d` was a data property. The two tops behave alike or an author has
     * to know which of the pair is the forgiving one.
     */
    private static boolean isTopFiller(@Nullable DLESyntaxParser.AtomContext atom) {
        return atom instanceof DLESyntaxParser.TopAtomContext
            || atom instanceof DLESyntaxParser.BottomAtomContext;
    }

    // ── Assertions about individuals ────────────────────────────────────────
    //
    // These are the strongest evidence in the language. `(a,b):r` can only be an object
    // property assertion and `(a,v):d` can only be a data property one, so the property's
    // kind is settled outright — no case convention, no propagation, no guess. The class in
    // `a:C` is likewise definitively a class.
    //
    // The individuals are deliberately left unclassified. An individual is neither a class
    // nor a role, and the visitor builds it as a named individual from the axiom itself;
    // putting it in mustBeClass would make it a barrier to role propagation for no reason.

    @Override
    public Void visitObjectAssertionAxiom(DLESyntaxParser.ObjectAssertionAxiomContext ctx) {
        if (classifyTriple(ctx.name(2), ctx.name(0), ctx.name(1), ctx.start.getLine())) {
            return null;
        }
        String property = ctx.name(2).getText();
        classifyUnknownRole(property);
        recordKindEvidence(property, false, ctx.start.getLine());
        return null;
    }

    /**
     * Classifies the names in a triple whose predicate OWL or RDFS already defines.
     *
     * <p>Returns false for an ordinary predicate, which stays a property assertion. For a
     * recognised one the predicate is <em>not</em> a property of this document — reading
     * {@code rdfs:domain} as one is what declared RDFS vocabulary as user vocabulary — and
     * each end says what its position says.
     *
     * <p>Evidence rather than decoration: {@code (p, C) : rdfs:domain} is how pass 2 comes
     * to know that {@code p} is a property at all, and whether it is a data one is left to
     * the rest of the document exactly as the {@code ∃p.⊤ ⊑ C} idiom leaves it.
     */
    private boolean classifyTriple(DLESyntaxParser.NameContext predicateCtx,
                                   DLESyntaxParser.NameContext subjectCtx,
                                   DLESyntaxParser.NameContext objectCtx,
                                   int line) {
        TriplePredicate predicate = TriplePredicate.forIri(resolve(predicateCtx.getText()));
        if (predicate == null) return false;
        classifyTriplePosition(subjectCtx.getText(), predicate.subjectPosition(), line);
        classifyTriplePosition(objectCtx.getText(), predicate.objectPosition(), line);
        if (predicate.tiesBothEnds()) {
            sameKindGroups.add(new KindGroup("triple",
                java.util.Arrays.asList(subjectCtx.getText(), objectCtx.getText())));
        }
        return true;
    }

    private void classifyTriplePosition(String name, TriplePredicate.Position position,
                                        int line) {
        switch (position) {
            case CLASS:
                markClass(name, Findings.Certainty.POSITIONAL, line);
                break;
            case PROPERTY:
                // Which kind is left open, so that data evidence anywhere still settles it.
                if (!dataPropertyNames.contains(name) && !annotationPropertyNames.contains(name)) {
                    objectPropertyNames.add(name);
                    findings.record(name, Findings.Kind.OBJECT_PROPERTY,
                        Findings.Certainty.DEFAULTED, line);
                }
                break;
            case OBJECT_PROPERTY:
                objectPropertyNames.add(name);
                recordKindEvidence(name, false, line);
                break;
            case INDIVIDUAL:
            case OPEN:
                break;
        }
    }

    @Override
    public Void visitNegativeObjectAssertionAxiom(
            DLESyntaxParser.NegativeObjectAssertionAxiomContext ctx) {
        String property = ctx.name(2).getText();
        classifyUnknownRole(property);
        recordKindEvidence(property, false, ctx.start.getLine());
        return null;
    }

    @Override
    public Void visitDataAssertionAxiom(DLESyntaxParser.DataAssertionAxiomContext ctx) {
        String property = ctx.name(1).getText();
        dataPropertyNames.add(property);
        objectPropertyNames.remove(property);
        recordKindEvidence(property, true, ctx.start.getLine());
        // Descend, so that a `^^` datatype in the value is seen. Returning here meant the
        // literal's own children were never visited, and `(a,"x"^^A):d` recorded nothing
        // about A at all — so a name used as a datatype here and as a class elsewhere was
        // invisible to the conflict rule.
        return visitChildren(ctx);
    }

    @Override
    public Void visitNegativeDataAssertionAxiom(
            DLESyntaxParser.NegativeDataAssertionAxiomContext ctx) {
        String property = ctx.name(1).getText();
        dataPropertyNames.add(property);
        objectPropertyNames.remove(property);
        recordKindEvidence(property, true, ctx.start.getLine());
        // Descend, so that a `^^` datatype in the value is seen. Returning here meant the
        // literal's own children were never visited, and `(a,"x"^^A):d` recorded nothing
        // about A at all — so a name used as a datatype here and as a class elsewhere was
        // invisible to the conflict rule.
        return visitChildren(ctx);
    }

    // Identity and distinctness name individuals only. An individual is neither a class
    // nor a role, so there is nothing to classify and nothing to propagate — and visiting
    // the children would be worse than useless, since a name in one of these positions
    // must not be drawn into the class or role hierarchy by some later guess.

    @Override
    public Void visitSameIndividualAxiom(DLESyntaxParser.SameIndividualAxiomContext ctx) {
        return null;
    }

    @Override
    public Void visitDifferentIndividualsAxiom(
            DLESyntaxParser.DifferentIndividualsAxiomContext ctx) {
        return null;
    }

    /**
     * {@code C(a)} — the predicate spelling of a class assertion.
     *
     * <p>Says the same thing about kinds as {@code a : C}: the first name is a class. The
     * second is an individual, which this pass does not track, and deliberately so — a name
     * can be an individual and a class at once, which is the punning case this form arrives
     * in, and recording individual-ness here would not change any decision the pass makes.
     *
     * @param ctx the parse tree for the assertion
     * @return null; this pass collects rather than returns
     */
    @Override
    public Void visitUnaryPredicateAssertion(
            DLESyntaxParser.UnaryPredicateAssertionContext ctx) {
        markClass(ctx.name(0).getText(), Findings.Certainty.POSITIONAL, ctx.start.getLine());
        return visitChildren(ctx);
    }

    /**
     * {@code r(a,b)} — the predicate spelling of an object property assertion.
     *
     * @param ctx the parse tree for the assertion
     * @return null; this pass collects rather than returns
     */
    @Override
    public Void visitBinaryPredicateAssertion(
            DLESyntaxParser.BinaryPredicateAssertionContext ctx) {
        if (classifyTriple(ctx.name(0), ctx.name(1), ctx.name(2), ctx.start.getLine())) {
            return visitChildren(ctx);
        }
        String property = ctx.name(0).getText();
        classifyUnknownRole(property);
        recordKindEvidence(property, false, ctx.start.getLine());
        return visitChildren(ctx);
    }

    /**
     * {@code d(a,"x")} — the predicate spelling of a data property assertion.
     *
     * @param ctx the parse tree for the assertion
     * @return null; this pass collects rather than returns
     */
    @Override
    public Void visitBinaryDataPredicateAssertion(
            DLESyntaxParser.BinaryDataPredicateAssertionContext ctx) {
        String property = ctx.name(0).getText();
        dataPropertyNames.add(property);
        objectPropertyNames.remove(property);
        recordKindEvidence(property, true, ctx.start.getLine());
        // Descend for the same reason visitDataAssertionAxiom does: a `^^` datatype in the
        // value is evidence too.
        return visitChildren(ctx);
    }

    /**
     * {@code HasKey(C (r) (d))} — a key in OWL functional syntax.
     *
     * <p>This form states the object/data split itself, which makes it the strongest kind
     * evidence available: a property in the data group is a data property because the
     * document said so, not because anything was inferred.
     *
     * @param ctx the parse tree for the axiom
     * @return null; this pass collects rather than returns
     */
    @Override
    public Void visitOfnHasKeyAxiom(DLESyntaxParser.OfnHasKeyAxiomContext ctx) {
        String cls = singleBareName(ctx.classExpr());
        if (cls != null) markClass(cls, Findings.Certainty.POSITIONAL, ctx.start.getLine());
        int depth = 0;
        for (org.antlr.v4.runtime.tree.ParseTree child : ctx.children) {
            if (child instanceof org.antlr.v4.runtime.tree.TerminalNode) {
                if ("(".equals(child.getText())) {
                    depth++;
                }
            } else if (child instanceof DLESyntaxParser.PropertyExprContext) {
                String property = child.getText().replace("\u207B", "");
                if (depth == 2) {
                    classifyUnknownRole(property);
                    recordKindEvidence(property, false, ctx.start.getLine());
                } else {
                    dataPropertyNames.add(property);
                    objectPropertyNames.remove(property);
                    recordKindEvidence(property, true, ctx.start.getLine());
                }
            }
        }
        return null;
    }

    @Override
    public Void visitClassAssertionAxiom(DLESyntaxParser.ClassAssertionAxiomContext ctx) {
        // Whichever way the visitor resolves the split, the class side is a class either
        // way, and that is all this pass needs. Only a bare name is recorded; a complex
        // expression is already unambiguous and its parts are classified by visiting it.
        String cls = singleBareName(ctx.classExpr());
        // A metaclass assertion is not a class assertion, so neither name is classified
        // as one: the subject is not an individual and `owl:Class` is not a class of this
        // document. Only the first half of that is observable — the visitor short-circuits
        // these statements, so marking `owl:Class` here would never reach the signature —
        // but the set is what the class barrier reads, and putting the OWL vocabulary in
        // it to no purpose is not worth the saving.
        if (cls != null
                && noteMetaclassKind(ctx.name().getText(), cls, ctx.start.getLine())) {
            return null;
        }
        if (cls != null) markClass(cls, Findings.Certainty.POSITIONAL, ctx.start.getLine());
        return visitChildren(ctx);
    }

    /** What `X : owl:Class` and its kin say about X, keyed by the metaclass IRI. */
    private static final Map<String, Findings.Kind> METACLASS_KINDS = new LinkedHashMap<>();
    static {
        METACLASS_KINDS.put(EntityTypeScanner.OWL_NS + "Class", Findings.Kind.CLASS);
        METACLASS_KINDS.put(EntityTypeScanner.OWL_NS + "ObjectProperty", Findings.Kind.OBJECT_PROPERTY);
        METACLASS_KINDS.put(EntityTypeScanner.OWL_NS + "DatatypeProperty", Findings.Kind.DATA_PROPERTY);
        METACLASS_KINDS.put(EntityTypeScanner.OWL_NS + "AnnotationProperty", Findings.Kind.ANNOTATION_PROPERTY);
        // owl:NamedIndividual and rdfs:Datatype are here to be recognised, not recorded: an
        // individual is not one of the kinds this pass has to settle, and a datatype is
        // settled by the pre-pass, which has to run before any filler mentioning it is read.
        METACLASS_KINDS.put(EntityTypeScanner.OWL_NS + "NamedIndividual", null);
        METACLASS_KINDS.put(EntityTypeScanner.RDFS_NS + "Datatype", null);
    }

    /**
     * Records what {@code X : owl:ObjectProperty} and its kin say about X.
     *
     * <p>Returns whether the statement was one of them, in which case it is not a class
     * assertion at all and neither name is classified as the assertion form would have
     * them: the subject is not an individual, and {@code owl:Class} is not a class of this
     * document.
     *
     * <p>The visitor has known these since the metaclass work; this pass did not, so a
     * document could say outright what a name was and pass one would still not know. The
     * Python implementation has recorded them from the start — see its {@code
     * _note_metaclass_kind} — and the two are meant to agree.
     *
     * <p>STATED: the document says the kind outright, as it does for {@code X ⊑
     * owl:topObjectProperty}, which is firmer than any position and firmer than anything
     * propagation reaches.
     */
    private boolean noteMetaclassKind(String subject, String metaclass, int line) {
        String iri = resolve(metaclass);
        if (iri == null || !METACLASS_KINDS.containsKey(iri)) return false;
        Findings.Kind kind = METACLASS_KINDS.get(iri);
        if (kind == Findings.Kind.CLASS) {
            markClass(subject, Findings.Certainty.STATED, line);
        } else if (kind == Findings.Kind.ANNOTATION_PROPERTY) {
            annotationPropertyNames.add(subject);
            findings.record(subject, kind, Findings.Certainty.STATED, line);
        } else if (kind != null) {
            boolean isData = kind == Findings.Kind.DATA_PROPERTY;
            // Not added to explicitRole. The `⊑ owl:topObjectProperty` path does, and
            // mirroring it here looked right, but the set only blocks data propagation
            // onto a name — and recordKind has just given this one STATED evidence of its
            // own, which the propagation guards already test. No input could be found
            // where the two differ, so the line went rather than stay unexplained.
            recordKind(subject, isData, Findings.Certainty.STATED, line);
            if (isData) {
                dataPropertyNames.add(subject);
                objectPropertyNames.remove(subject);
            } else if (!dataPropertyNames.contains(subject)) {
                objectPropertyNames.add(subject);
            }
        }
        return true;
    }


    /**
     * Classifies a name as an object property and records that as evidence.
     *
     * <p>For the positions that are object-only by construction — a chain's super-property,
     * and either side of an inverse. They used to call {@code objectPropertyNames.add}
     * directly, so {@code recordKindEvidence} was never reached and the conflict check could
     * not see them.
     */
    private void recordObjectOnly(String name, org.antlr.v4.runtime.ParserRuleContext ctx) {
        objectPropertyNames.add(name);
        recordKindEvidence(name, false, ctx.start.getLine());
    }

    private void recordObjectOnly(DLESyntaxParser.NameContext nameCtx,
                                  org.antlr.v4.runtime.ParserRuleContext ctx) {
        recordObjectOnly(nameCtx.getText(), ctx);
    }

    /** A position only one kind of property can occupy. */
    private void recordKindEvidence(String name, boolean isData, int line) {
        recordKind(name, isData, Findings.Certainty.POSITIONAL, line);
    }

    private void recordKind(String name, boolean isData, Findings.Certainty certainty,
                            int line) {
        findings.record(name,
            isData ? Findings.Kind.DATA_PROPERTY : Findings.Kind.OBJECT_PROPERTY,
            certainty, line);
    }

    /**
     * A characteristic OWL defines only for object properties, applied to a data property.
     *
     * <p>Checked before the generic kind clash so the message can name the keyword. The
     * clash would otherwise be reported, correctly but unhelpfully, as one IRI being used as
     * both kinds of property.
     */
    private void reportObjectOnlyCharacteristicOnDataProperty() {
        for (Map.Entry<String, String> use : objectOnlyCharacteristicUse.entrySet()) {
            Findings.Finding data =
                findings.firmestOf(use.getKey(), Findings.Kind.DATA_PROPERTY);
            if (data == null || !data.certainty.isEvidence()) continue;
            throw new DLESemanticException(
                use.getValue() + " applies to object properties only, and " + use.getKey()
                    + " is used as a data property in this document. There is no "
                    + use.getValue() + " for data properties; Func is the only"
                    + " characteristic that has both forms.",
                data.line, 0);
        }
    }

    /**
     * Reports a name the document gives two different property kinds.
     *
     * <p>OWL 2 DL requires the property IRI sets to be disjoint, and DLe has one statement
     * per kind, so such a name can be neither written nor loaded. It used to be resolved
     * quietly by letting data win, which gave four different outcomes for four documents
     * saying the same contradictory thing: two misleading messages about datatypes and class
     * fillers, one accurate message, and one document accepted in silence that then declared
     * the name as both kinds at once.
     *
     * <p>One rule for all three pairs. It used to be a loop over object-versus-data followed
     * by two more for the annotation pairs, which is why the annotation kind went unwatched
     * for so long — adding a kind meant remembering to add another loop.
     *
     * <p>A class and a property is not a conflict: that is the pun DLe carries on purpose.
     * Nor is a guess ever half of one — it loses to the evidence instead, which is what
     * {@link Findings.Certainty#isEvidence} decides.
     */
    private void reportKindConflicts() {
        reportObjectOnlyCharacteristicOnDataProperty();
        Set<String> candidates = new LinkedHashSet<>();
        findings.names().forEach(candidates::add);
        candidates.addAll(objectPropertyNames);
        candidates.addAll(dataPropertyNames);
        for (String name : candidates) {
            reportDatatypeUsedAsAProperty(name);
            reportDatatypeUsedAsAClass(name);
        }
        for (String name : findings.names()) {
            // Per finding, not per name. An object finding that came from a predicate filler
            // is not evidence of anything — the filler is a predicate reference, not a class
            // — so that finding is excluded and the rest of the name's evidence is judged
            // normally. Skipping the whole name instead hid genuine conflicts elsewhere in
            // the document and left the filler being blamed for them.
            Findings.Finding[] clash =
                findings.propertyKindConflict(name, f -> fromPredicateFiller(name, f));
            if (clash == null) continue;
            throw new DLESemanticException(
                name + " is used as " + clash[0].kind.description() + " on line "
                    + clash[0].line + " and as " + clash[1].kind.description()
                    + " on line " + clash[1].line
                    + ". An IRI can be one or the other, not both.",
                Math.max(clash[0].line, clash[1].line), 0);
        }
    }

    /**
     * Marks a name as a class, recording why.
     *
     * <p>Paired with the set rather than replacing it: the set is what propagation walks,
     * and the finding is what makes a class visible to the conflict rule — which is how a
     * pun is told apart from a contradiction. Recorded through one method so the two cannot
     * drift apart.
     */
    private void markClass(String name, Findings.Certainty certainty, int line) {
        mustBeClass.add(name);
        findings.record(name, Findings.Kind.CLASS, certainty, line);
    }

    /**
     * Where each object-only characteristic was applied, for the diagnostic.
     *
     * <p>The kind clash is reportable from the findings alone, but the message would be the
     * generic one — "p is used as an object property on line 3 and as a data property on
     * line 2" — where naming the keyword and saying that Func is the exception is far more
     * use. Kept in the same shape as {@code invertedRoleUse}, which exists for the same
     * reason.
     */
    private final Map<String, String> objectOnlyCharacteristicUse = new LinkedHashMap<>();

    /**
     * Carries a kind across a subsumption edge, recording that that is how it got there.
     *
     * <p>PROPAGATED, never POSITIONAL: a name reached this way has no position of its own
     * saying what it is, and recording otherwise would let it contradict something later on
     * evidence it does not have. It is still evidence, and firmer than the case convention,
     * which is what lets it settle a name the convention would have guessed wrong.
     *
     * <p>That only holds because the caller propagates *from* evidence. When the guards read
     * set membership instead, this method re-exported the convention's own guesses as
     * PROPAGATED, and a guess then outranked a position — the exact inversion the paragraph
     * above describes. The comment was accurate about the intent and the code did the
     * opposite.
     *
     * @return true when this changed anything, for the fixpoint loop
     */
    private boolean propagateKind(String from, String to, Findings.Kind kind) {
        boolean changed = kind == Findings.Kind.DATA_PROPERTY
            ? dataPropertyNames.add(to) | objectPropertyNames.remove(to)
            : objectPropertyNames.add(to);
        if (!findings.hasEvidenceFor(to, kind)) {
            Findings.Finding source = findings.firmestOf(from, kind);
            findings.record(to, kind, Findings.Certainty.PROPAGATED,
                source == null ? 0 : source.line);
            changed = true;
        }
        return changed;
    }

    /** A characteristic OWL defines for object properties only. */
    private void objectOnlyCharacteristic(String keyword,
                                          DLESyntaxParser.PropertyExprContext ctx, int line) {
        String name = PropertyExprs.coreNameText(ctx);
        objectPropertyNames.add(name);
        findings.record(name, Findings.Kind.OBJECT_PROPERTY,
            Findings.Certainty.POSITIONAL, line);
        objectOnlyCharacteristicUse.putIfAbsent(name, keyword);
    }

    private void classifyUnknownRole(String name) {
        if (!dataPropertyNames.contains(name)) {
            objectPropertyNames.add(name);
            findings.record(name, Findings.Kind.OBJECT_PROPERTY,
                Findings.Certainty.DEFAULTED, 0);
        }
    }

    /**
     * {@code p ⊑ᵣ q} — a role inclusion, said rather than inferred.
     *
     * <p>Both sides are roles by position, which is the whole point of the operator: it is
     * written where {@code ⊑} would be read as a subsumption between classes, because the
     * super-property is punned as one.
     *
     * <p>Which kind of role is deliberately left open. {@code pinsKind} is false, exactly as
     * for the domain idiom {@code ∃p.⊤ ⊑ C}: the operator says "a role", not which, and
     * recording object evidence here would stop a data property beneath a data property
     * from being recognised as one. The group below is what carries the answer across —
     * OWL has no axiom that mixes the two hierarchies, so evidence on either end settles
     * both ends.
     */
    @Override
    public Void visitSubRoleAxiom(DLESyntaxParser.SubRoleAxiomContext ctx) {
        // Held over rather than classified here. An annotation property is a property too,
        // and OWL has SubAnnotationPropertyOf, but the `range` or `@ann` that says a name
        // is one may appear below this line — classifying on sight made `ap ⊑ᵣ bp` report
        // ap as both an annotation property and an object property, for a document that
        // says nothing of the kind.
        // `p ⊑ᵣ owl:topDataProperty` is the kind marker, not a role inclusion. It is
        // written with this operator precisely when `p` is also a class, where `⊑` would
        // read as a class subsumption — so this is the only spelling available, and
        // treating it as an ordinary inclusion made a group with `owl:topDataProperty` in
        // it. Nothing records a kind for that name, so the group settled nothing and the
        // property fell to the object default: the one line stating the kind outright was
        // the one line that did not reach it (#87).
        //
        // Handled before the positions are collected, because classifyRoleInclusionPositions
        // would otherwise write the name into objectPropertyNames as a default.
        String markerSub = PropertyExprs.coreNameText(ctx.propertyExpr(0));
        String markerSup = PropertyExprs.coreNameText(ctx.propertyExpr(1));
        String topProperty = markerSup == null ? null : topPropertyIri(markerSup);
        if (markerSub != null && topProperty != null
                && !PropertyExprs.isInverse(ctx.propertyExpr(0))) {
            explicitRole.add(markerSub);
            // STATED, as for the `⊑` spelling: the document says the kind outright, which
            // is firmer than any position and firmer than anything propagation reaches.
            recordKind(markerSub, TOP_DATA_PROPERTY_IRI.equals(topProperty),
                Findings.Certainty.STATED, ctx.start.getLine());
            if (TOP_DATA_PROPERTY_IRI.equals(topProperty)) {
                dataPropertyNames.add(markerSub);
                objectPropertyNames.remove(markerSub);
            } else if (!dataPropertyNames.contains(markerSub)) {
                objectPropertyNames.add(markerSub);
            }
            return null;
        }

        roleInclusionPositions.addAll(ctx.propertyExpr());
        List<String> names = new ArrayList<>();
        for (DLESyntaxParser.PropertyExprContext propCtx : ctx.propertyExpr()) {
            String name = PropertyExprs.coreNameText(propCtx);
            if (name != null) names.add(name);
        }
        if (names.size() > 1) {
            sameKindGroups.add(new KindGroup("role inclusion", names));
            roleInclusionPairs.add(names.get(0) + '\u0000' + names.get(1));
        }
        return visitChildren(ctx);
    }

    /**
     * Records the {@code ⊑ᵣ} positions as roles, now that the document has been read.
     *
     * <p>A name already known to be an annotation property is left alone: that is a role
     * too, with its own OWL axiom, and forcing the object reading on it would manufacture
     * a kind clash out of a document that never had one. Everything else is a role whose
     * kind is still open — {@code pinsKind} is false, exactly as for the domain idiom
     * {@code ∃p.⊤ ⊑ C}, so that data evidence anywhere can still settle it.
     */
    private void classifyRoleInclusionPositions() {
        for (DLESyntaxParser.PropertyExprContext propCtx : roleInclusionPositions) {
            String name = PropertyExprs.coreNameText(propCtx);
            if (name != null && annotationPropertyNames.contains(name)) continue;
            classifyProp(propCtx, false, false);
        }
    }

    // ── Property chain axioms ────────────────────────────────────────────────

    @Override
    public Void visitSubPropertyChainAxiom(DLESyntaxParser.SubPropertyChainAxiomContext ctx) {
        // All positions in a chain axiom are object properties
        for (DLESyntaxParser.PropertyExprContext propCtx : ctx.chainExpr().propertyExpr()) {
            classifyProp(propCtx, false, true);
        }
        // The super of a chain is object-only, exactly as the members are, so it is
        // evidence too. It used not to be recorded, which left the conflict check blind: a
        // document with `(a,"5"):d` and `p ∘ q ⊑ d` declared `d` as both kinds in silence.
        recordObjectOnly(PropertyExprs.coreName(ctx.propertyExpr()), ctx);
        return visitChildren(ctx);
    }

    @Override
    public Void visitPropertyChainEquivAxiom(DLESyntaxParser.PropertyChainEquivAxiomContext ctx) {
        // `d ≡ p ∘ q` still takes a bare name on the left; only the nine rules that OWL
        // defines over a property expression were widened.
        recordObjectOnly(ctx.name(), ctx);
        for (DLESyntaxParser.PropertyExprContext propCtx : ctx.chainExpr().propertyExpr()) {
            classifyProp(propCtx, false, true);
        }
        return visitChildren(ctx);
    }

    // ── Chained equiv-sub axiom ──────────────────────────────────────────────

    @Override
    public Void visitChainedEquivSubAxiom(DLESyntaxParser.ChainedEquivSubAxiomContext ctx) {
        // A ≡ B ⊑ C — all three positions are object properties
        for (DLESyntaxParser.PropertyExprContext propCtx : ctx.propertyExpr()) {
            classifyProp(propCtx, false, true);
        }
        return visitChildren(ctx);
    }

    // ── Inverse property atom ─────────────────────────────────────────────────

    @Override
    public Void visitInversePropertyAtom(DLESyntaxParser.InversePropertyAtomContext ctx) {
        // The base name is always an object property — a data property cannot have an
        // inverse, since that would put a literal in the subject position. Recording it as
        // evidence is what makes a contradiction reportable: without it, `(a,"5"):d` beside
        // `q ≡ d⁻` produced an ontology declaring `d` as both kinds, in silence.
        recordObjectOnly(PropertyExprs.coreNameText(ctx.propertyExpr()), ctx);
        return visitChildren(ctx);
    }

    // ── Equiv axiom classification ───────────────────────────────────────────

    @Override
    public Void visitEquivAxiom(DLESyntaxParser.EquivAxiomContext ctx) {
        // Every operand, not just the first two: `≡` chains, so `A ≡ B ≡ C` has three and
        // the third used to be invisible here while the reader built an axiom from it.
        List<DLESyntaxParser.ClassExprContext> operands = ctx.classExpr();
        int n = operands.size();

        // p ≡ q⁻ — an inverse is object-only, so each bare name beside one is evidence.
        // Recording it is what lets a contradiction be reported rather than resolved
        // silently into the dual-kind ontology OWL 2 DL forbids.
        boolean anyInverse = false;
        for (int i = 0; i < n; i++) {
            if (singleInverseAtom(operands.get(i)) != null) anyInverse = true;
        }
        if (anyInverse) {
            for (int i = 0; i < n; i++) {
                String bare = singleBareName(operands.get(i));
                if (bare != null && singleInverseAtom(operands.get(i)) == null) {
                    recordObjectOnly(bare, ctx);
                }
            }
        }

        // All bare, all spelled like roles — `p ≡ q ≡ r`. Says "roles", not which kind, so
        // it goes through classifyUnknownRole and the group below settles the kind.
        List<String> bare = new ArrayList<>();
        boolean allBare = true;
        for (int i = 0; i < n; i++) {
            String name = singleBareName(operands.get(i));
            if (name == null) allBare = false; else bare.add(name);
        }
        if (allBare && bare.stream().allMatch(this::caseSuggestsRole)) {
            bare.forEach(this::classifyUnknownRole);
        }
        // Tied together whatever their spelling, so evidence on any one of them reaches the
        // rest. Only groups that are entirely bare names can be properties at all.
        if (allBare && bare.size() > 1) {
            sameKindGroups.add(new KindGroup("equivalence", bare));
        }

        // A ≡ (complex) → A is a class. An inverse atom is a property expression, not a
        // complex class, so a name beside one is excluded — and so is a data range, which
        // makes the statement a datatype definition. Without that exclusion every
        // `MyType ≡ [xsd:string ⊓ [minLength 3]]` marked MyType a class as well as a
        // datatype, so the two findings were inseparable and the datatype/class overlap
        // could not be told from a definition.
        if (!allBare) {
            for (int i = 0; i < n; i++) {
                String name = singleBareName(operands.get(i));
                if (name == null) continue;
                boolean besideAComplexClass = false;
                for (int j = 0; j < n; j++) {
                    if (j != i && isDataClassExpr(operands.get(j))) continue;
                    if (j != i && singleBareName(operands.get(j)) == null
                            && singleInverseAtom(operands.get(j)) == null) {
                        besideAComplexClass = true;
                    }
                }
                if (besideAComplexClass) {
                    markClass(name, Findings.Certainty.POSITIONAL, ctx.start.getLine());
                }
            }
        }
        return visitChildren(ctx);
    }

    // ── Boolean class constructors ───────────────────────────────────────────

    /**
     * A bare name under {@code ⊓}, {@code ⊔} or {@code ¬} is a class.
     *
     * <p>Those three build class expressions and nothing else — OWL has no intersection,
     * union or complement of properties — so the position states the kind rather than
     * suggesting it, and is POSITIONAL. Without it the case convention had the last word:
     * {@code a ⊑ b} guessed both names roles, the guess propagated, {@code a ≡ b ⊓ c} was
     * built as an equivalence of properties, and what the user saw was a
     * {@code ClassCastException} naming an OWL API implementation class.
     *
     * <p>The datatype reading needs no rule of its own and cannot collide with this one. A
     * data range is recognised from its operands already being datatypes —
     * {@code ∀d.(xsd:string ⊔ xsd:integer)} settles {@code d} that way — so a name already
     * known to be a datatype is left alone here, and a name that is not known to be one
     * can never be the operand that makes the expression a data range.
     */
    @Override
    public Void visitIntersectionOf(DLESyntaxParser.IntersectionOfContext ctx) {
        // `p ⊓ q ⊑ ⊥` is DLe's spelling of property disjointness, and is the one place the
        // operands of `⊓` are not classes. Left alone rather than decided twice: it has its
        // own rule in visitSubClassAxiom, which also weighs the case convention, and the two
        // must not disagree about the same line.
        if (!isDisjointPropertyIdiom(ctx)) {
            markBooleanOperand(primaryBareName(ctx.primary()), ctx.start.getLine());
            markLeafOperand(ctx.intersectionExpr(), ctx.start.getLine());
        }
        return visitChildren(ctx);
    }

    @Override
    public Void visitUnionOf(DLESyntaxParser.UnionOfContext ctx) {
        markBooleanOperand(singleBareName(ctx.classExpr()), ctx.start.getLine());
        markLeafOperand(ctx.intersectionExpr(), ctx.start.getLine());
        return visitChildren(ctx);
    }

    @Override
    public Void visitComplement(DLESyntaxParser.ComplementContext ctx) {
        markBooleanOperand(primaryBareName(ctx.primary()), ctx.start.getLine());
        return visitChildren(ctx);
    }

    /**
     * Marks the left operand of a chain, which is another {@code intersectionExpr}.
     *
     * <p>{@code a ⊓ b ⊓ c} nests to the left, so every operand but the innermost is reached
     * as some {@code IntersectionOf}'s own primary. The innermost is a {@code PrimaryWrap}
     * and is reached from nowhere else — without this, the first name in every intersection
     * went unmarked.
     */
    private void markLeafOperand(DLESyntaxParser.IntersectionExprContext inter, int line) {
        if (inter instanceof DLESyntaxParser.PrimaryWrapContext) {
            markBooleanOperand(
                primaryBareName(((DLESyntaxParser.PrimaryWrapContext) inter).primary()), line);
        }
    }

    /** Records class evidence for one Boolean operand, unless it is already a datatype. */
    private void markBooleanOperand(String name, int line) {
        if (name == null || isDefinitelyADatatype(name)) return;
        markClass(name, Findings.Certainty.POSITIONAL, line);
    }

    /** Whether this intersection is the {@code p ⊓ q ⊑ ⊥} property-disjointness idiom. */
    private boolean isDisjointPropertyIdiom(DLESyntaxParser.IntersectionExprContext ctx) {
        org.antlr.v4.runtime.tree.ParseTree node = ctx;
        while (node instanceof DLESyntaxParser.IntersectionExprContext) {
            node = node.getParent();
        }
        if (!(node instanceof DLESyntaxParser.ClassExprContext)) return false;
        org.antlr.v4.runtime.tree.ParseTree parent = node.getParent();
        if (!(parent instanceof DLESyntaxParser.SubClassAxiomContext)) return false;
        DLESyntaxParser.SubClassAxiomContext sub = (DLESyntaxParser.SubClassAxiomContext) parent;
        return sub.classExpr(0) == node && isBottomClassExpr(sub.classExpr(1));
    }

    // ── Sub-property pair collection ─────────────────────────────────────────

    @Override
    public Void visitSubClassAxiom(DLESyntaxParser.SubClassAxiomContext ctx) {
        // DisjointObjectProperties: p ⊓ q ⊑ ⊥
        //
        // Through classifyUnknownRole, not addAll. Disjointness holds between properties of
        // either kind, so this line says "roles" and not which — and adding to the object
        // set unconditionally overwrote a data classification the document had already
        // made. Which answer you got then depended on where this line sat: with the
        // datatype restrictions above it the names came out object properties, below it
        // data ones, from the same three axioms. The `Disj(p, q)` spelling of the same
        // axiom now routes by kind, and this one has to agree with it.
        List<String> intersected = allIntersectedBareNames(ctx.classExpr(0));
        if (intersected != null && isBottomClassExpr(ctx.classExpr(1))
                // caseSuggestsRole, not a hand-written case test. This was the last place
                // in the file spelling the convention itself, and it spelled a different
                // one: charAt(0) on the whole name, so a prefixed or digit-initial name
                // failed it. `EX:p ⊓ EX:q ⊑ ⊥` therefore read as a class intersection
                // while `Disj(EX:p, EX:q)` — the same axiom — read as properties.
                && intersected.stream().allMatch(this::caseSuggestsRole)) {
            intersected.forEach(this::classifyUnknownRole);
            // The same group as `Disj(p, q)`, because it is the same axiom. Without it the
            // two spellings disagreed again: `Disj(d, e)` took the kind from its partner
            // while `d ⊓ e ⊑ ⊥` left one member at the object default, and the visitor then
            // refused the whole statement for mixing kinds.
            if (intersected.size() > 1) {
                sameKindGroups.add(new KindGroup("disjointness", intersected));
            }
        }

        String lhs = singleBareName(ctx.classExpr(0));
        String rhs = singleBareName(ctx.classExpr(1));

        // X ⊑ ⊤ needs no special handling here: ⊤ is not a name, so the `rhs == null`
        // branch at the end of this method already puts X in mustBeClass, which is the
        // barrier. It stays an ordinary subsumption otherwise, which is what keeps the
        // corpus documents that open their blocks with it unaffected.

        // X ⊑ owl:topObjectProperty — a declaration that X is a role, not a subsumption
        // to record.  Written by the storer for a name whose kind the reader could not
        // otherwise infer: a pun, or one that breaks the case convention.
        // T \u2291 rdfs:Literal \u2014 a declaration that T is a datatype. Recorded in the pre-pass
        // too, so that a use of T above this line resolves the same way as one below it.
        if (lhs != null && rhs != null && RDFS_LITERAL_IRI.equals(resolve(rhs))) {
            markDatatype(lhs, ctx.start.getLine());
            return null;
        }

        String topProperty = rhs == null ? null : topPropertyIri(rhs);
        if (lhs != null && topProperty != null) {
            explicitRole.add(lhs);
            // STATED: the document says the kind outright, which is firmer than any
            // position and firmer than anything propagation can reach.
            recordKind(lhs, TOP_DATA_PROPERTY_IRI.equals(topProperty),
                Findings.Certainty.STATED, ctx.start.getLine());
            if (TOP_DATA_PROPERTY_IRI.equals(topProperty)) {
                dataPropertyNames.add(lhs);
                objectPropertyNames.remove(lhs);
            } else if (!dataPropertyNames.contains(lhs)) {
                objectPropertyNames.add(lhs);
            }
            return null;
        }

        if (lhs != null && rhs != null) {
            subPropertyPairs.computeIfAbsent(lhs, k -> new HashSet<>()).add(rhs);
            // Heuristic: a camelCase local part is almost certainly a property. A prefix
            // does not change that — see caseSuggestsRole, which is also what the writer
            // consults before deciding a kind needs stating.
            if (!objectPropertyNames.contains(lhs) && !dataPropertyNames.contains(lhs)
                    && !objectPropertyNames.contains(rhs) && !dataPropertyNames.contains(rhs)
                    && caseSuggestsRole(lhs) && caseSuggestsRole(rhs)) {
                objectPropertyNames.add(lhs);
                objectPropertyNames.add(rhs);
                // GUESSED, and recorded as such. The convention is the weakest thing that
                // can put a name in a set, and propagation must not carry it as though the
                // document had said it. Recording nothing here is what let a guess be
                // re-exported as PROPAGATED evidence and then outrank a real position:
                // `appState ⊑ calcList` / `calcList ⊑ calcValue` / `⊤ ⊑ ∀appState.{"a"}`
                // guessed both parents object, and the data evidence could not get past it.
                findings.record(lhs, Findings.Kind.OBJECT_PROPERTY,
                    Findings.Certainty.GUESSED, ctx.start.getLine());
                findings.record(rhs, Findings.Kind.OBJECT_PROPERTY,
                    Findings.Certainty.GUESSED, ctx.start.getLine());
            }
        }
        // A ⊑ B⁻ — lhs must be an object property (inverse forces the interpretation),
        // which makes it evidence.
        if (lhs != null && singleInverseAtom(ctx.classExpr(1)) != null) {
            recordObjectOnly(lhs, ctx);
        }
        // r⁻ ⊑ s — the mirror, which was missing. An inverse on the left is a property
        // expression, and OWL has no axiom relating one of those to a class, so the right
        // must be an object property as well. Without it the right-hand name was left
        // unclassified and defaulted to a class, and the writer's own `r⁻ ⊑ s` came back as
        // "expected a class expression here, but found ObjectInverseOf(…)" — a document DLe
        // had written and could not read.
        if (rhs != null && singleInverseAtom(ctx.classExpr(0)) != null) {
            recordObjectOnly(rhs, ctx);
        }
        // A ⊑ (complex) → A is definitively a class; (complex) ⊑ B → B is a class.
        // Exclude inverse-atom RHS/LHS since those are property expressions.
        if (lhs != null && rhs == null && singleInverseAtom(ctx.classExpr(1)) == null) {
            // `X ⊑ ⊤` is the document saying outright that X is a concept — the class
            // counterpart of the two property markers, and what §6.3 of the design leans on
            // to put a class under a pun beyond the reach of role propagation. So it is
            // STATED, the firmest tier, which previously had no producer at all: every class
            // finding was POSITIONAL, and a statement carried no more weight than a position.
            // Any other complex right-hand side really is just a position.
            boolean statedOutright =
                Parens.atomOf(ctx.classExpr(1)) instanceof DLESyntaxParser.TopAtomContext;
            markClass(lhs,
                statedOutright ? Findings.Certainty.STATED : Findings.Certainty.POSITIONAL,
                ctx.start.getLine());
        }
        if (lhs == null && rhs != null && singleInverseAtom(ctx.classExpr(0)) == null)
            markClass(rhs, Findings.Certainty.POSITIONAL, ctx.start.getLine());
        return visitChildren(ctx);
    }

    // ── Propagation ──────────────────────────────────────────────────────────

    /**
     * Whether a name is a datatype for certain, rather than merely by its namespace.
     *
     * <p>{@link #isDatatypeIri} answers on the namespace, which is what the case convention
     * needs — every name under the XSD namespace is beyond the convention's reach. It is too
     * loose to refuse a document over: {@code xsd:p} is not a datatype, and a document that
     * binds its default prefix to the XSD namespace has ordinary names resolving there.
     * Refusal needs the strict question: a real built-in, or one this document defines.
     */
    private boolean isDefinitelyADatatype(String name) {
        if (datatypeNames.contains(name)) return true;
        String iri = resolve(name);
        if (iri == null) return false;
        // An import declaring it is as definite as this document declaring it.
        return importedDatatypeIris.contains(iri)
            || org.semanticweb.owlapi.vocab.OWL2Datatype.isBuiltIn(
                org.semanticweb.owlapi.model.IRI.create(iri));
    }

    /** Whether this finding is the object evidence a predicate filler produced. */
    private boolean fromPredicateFiller(String name, Findings.Finding finding) {
        if (finding.kind != Findings.Kind.OBJECT_PROPERTY) return false;
        Map<Integer, String> byLine = objectEvidenceFillerByLine.get(name);
        if (byLine == null) return false;
        String filler = byLine.get(finding.line);
        return filler != null && predicateNames.contains(filler);
    }

    /**
     * A datatype and a class cannot share an IRI either.
     *
     * <p>OWL 2 DL keeps class IRIs and datatype IRIs disjoint, so this is the same kind of
     * violation as datatype-and-property, not the pun DLe allows. It is reachable through a
     * datatype position: {@code (a,"x"^^A):d} makes {@code A} a datatype and {@code A ⊑ B}
     * makes it a class, and the grammar's {@code ^^ name} accepts any name at all.
     *
     * <p>This could not be checked until a datatype definition stopped marking its own name
     * as a class: {@code MyType ≡ [xsd:string ⊓ [minLength 3]]} recorded both findings, so
     * every definition looked like this violation.
     */
    private void reportDatatypeUsedAsAClass(String name) {
        Findings.Finding datatype = findings.firmestOf(name, Findings.Kind.DATATYPE);
        Findings.Finding cls = findings.firmestOf(name, Findings.Kind.CLASS);
        if (datatype == null || !datatype.certainty.isEvidence()) return;
        if (cls == null || !cls.certainty.isEvidence()) return;
        throw new DLESemanticException(
            name + " is used as a datatype on line " + datatype.line + " and as a class on"
                + " line " + cls.line + ". OWL keeps datatypes and classes in separate sets,"
                + " so one IRI cannot be both.",
            Math.max(datatype.line, cls.line), 0);
    }

    /**
     * A datatype and a property cannot share an IRI.
     *
     * <p>Class and property is a pun DLe allows on purpose. Datatype and property is not one:
     * OWL 2 DL keeps datatypes in a set disjoint from every property set, so the result is
     * not a document with two readings but a document outside the profile.
     *
     * <p>Nothing checked it, and a datatype position records no finding of its own, so
     * {@code xsd:string} was invisible to the conflict rule. {@code x \u2261 xsd:string}
     * followed by {@code A \u2291 \u2203x.B} therefore produced
     * {@code Declaration(ObjectProperty(xsd:string))} — reserved vocabulary as an object
     * property, with the datatype definition gone and an invented label on it — at exit 0.
     */
    private void reportDatatypeUsedAsAProperty(String name) {
        if (!isDefinitelyADatatype(name)) return;
        for (Findings.Kind kind : Findings.Kind.values()) {
            if (!kind.isProperty()) continue;
            Findings.Finding found = findings.firmestOf(name, kind);
            if (found == null || !found.certainty.isEvidence()) continue;
            throw new DLESemanticException(
                name + " is a datatype, and is used as " + kind.description() + " on line "
                    + found.line + ". OWL keeps datatypes and properties in separate sets, so"
                    + " one IRI cannot be both — unlike a class and a property, which may"
                    + " share a name.",
                found.line, 0);
        }
    }

    /**
     * Propagates property classifications through sub-property axioms until
     * no new names are added.  Must be called after visiting the full tree.
     *
     * <p>Two phases:
     * <ol>
     *   <li>Propagate {@code mustBeClass} upward (sub → sup): if A is definitively a class
     *       and A ⊑ B, then B is also a class.  This marks the SNOMED-CT concept-hierarchy
     *       root before role propagation reaches it.</li>
     *   <li>Propagate role classifications, skipping any node in {@code mustBeClass}.
     *       This stops attribute-hierarchy propagation from bleeding into the concept
     *       hierarchy at the shared root.</li>
     * </ol>
     */
    /**
     * The four OWL properties whose kind is fixed by the specification.
     *
     * <p>Their local parts are lower case, so the case convention guessed them to be object
     * properties like anything else: {@code owl:topDataProperty ⊑ x} produced
     * {@code Declaration(ObjectProperty(owl:topDataProperty))} — reserved vocabulary used as
     * the wrong kind of property, out of the OWL 2 DL profile. The marker rules only look at
     * a top property in the *super* position, so in any other position nothing settled it.
     */
    private static Map<String, Boolean> reservedPropertyIsData() {
        return Map.of(
            OWL_NS + "topObjectProperty", Boolean.FALSE,
            OWL_NS + "bottomObjectProperty", Boolean.FALSE,
            OWL_NS + "topDataProperty", Boolean.TRUE,
            OWL_NS + "bottomDataProperty", Boolean.TRUE);
    }

    /** Forces the fixed kind on any reserved property the document mentions. */
    private void seedReservedPropertyKinds() {
        Set<String> seen = new LinkedHashSet<>();
        findings.names().forEach(seen::add);
        seen.addAll(objectPropertyNames);
        seen.addAll(dataPropertyNames);
        for (Map.Entry<String, Set<String>> e : subPropertyPairs.entrySet()) {
            seen.add(e.getKey());
            seen.addAll(e.getValue());
        }
        Map<String, Boolean> reserved = reservedPropertyIsData();
        for (String name : seen) {
            String resolved = resolve(name);
            // Map.of refuses a null key even for a lookup, and a bare name in a document
            // with no default prefix resolves to nothing.
            Boolean isData = resolved == null ? null : reserved.get(resolved);
            if (isData == null) continue;
            if (isData) {
                dataPropertyNames.add(name);
                objectPropertyNames.remove(name);
            } else {
                objectPropertyNames.add(name);
                dataPropertyNames.remove(name);
            }
            // STATED: OWL says what these are, which is firmer than anything a document can
            // put in a position.
            findings.record(name,
                isData ? Findings.Kind.DATA_PROPERTY : Findings.Kind.OBJECT_PROPERTY,
                Findings.Certainty.STATED, 0);
        }
    }

    /**
     * Withdraws a role guess the document went on to contradict.
     *
     * <p>The case convention writes into the role sets as it goes — {@code a ⊑ b} puts both
     * names there on the strength of their spelling — and nothing ever took them out. A
     * later line saying otherwise could not be heard: {@code a ≡ b ⊓ c} puts every name in
     * a position only a class can occupy, and all three were marked classes, but they were
     * already object properties too, so the equivalence was built between properties and an
     * OWL API cast failed in front of the user. Order made no difference, because the guess
     * does not consult {@code mustBeClass} either.
     *
     * <p>Certainty settles it. A guess is the weakest thing that can put a name in a set, so
     * class evidence outranks it; a role finding as firm or firmer stays, which leaves a
     * stated kind alone and leaves a genuine pun — a name that is a class in one position
     * and a property in another, on evidence both times — exactly as it was.
     */
    private void retractRoleGuessesBeatenByClassEvidence() {
        for (String name : mustBeClass) {
            Findings.Finding cls = findings.firmestOf(name, Findings.Kind.CLASS);
            if (cls == null || !cls.certainty.isEvidence()) continue;
            retractIfWeaker(name, Findings.Kind.OBJECT_PROPERTY, objectPropertyNames, cls);
            retractIfWeaker(name, Findings.Kind.DATA_PROPERTY, dataPropertyNames, cls);
        }
    }

    private void retractIfWeaker(String name, Findings.Kind roleKind,
                                 Set<String> roleNames, Findings.Finding cls) {
        if (!roleNames.contains(name)) return;
        Findings.Finding role = findings.firmestOf(name, roleKind);
        // Nothing recorded at all is left alone: the membership came from somewhere that
        // does not report why, and removing it on no stated grounds is how a real
        // classification gets lost.
        // Only a guess is withdrawn, which is what the paragraph above already claims this
        // method does. A guess is DEFAULTED or GUESSED; from PROPAGATED up is evidence.
        //
        // This was a comparison of certainties, and that is not the same test. A role a
        // *position* had proved — a range, an inverse, a chain — records POSITIONAL, while
        // `X ⊑ ⊤` records CLASS at STATED, so the class outranked it and the role was
        // withdrawn. Both are true of a punned name. Retracting one is what destroyed the
        // pun: the super then resolved to a class, and `p ⊑ q` beneath it coerced p to a
        // class as well, inventing a class identity for a name the document had only ever
        // used as a property (#75).
        //
        // The comparison is not kept alongside this. `cls` is already required to be
        // evidence, so a role that is not cannot outrank it, and the test would never
        // decide anything.
        if (role == null || role.certainty.isEvidence()) return;
        roleNames.remove(name);
    }

    void propagatePropertyTypes() {
        classifyRoleInclusionPositions();
        seedReservedPropertyKinds();
        // Before the conflict reports: a guess the document contradicted is not one of the
        // two sides of a contradiction, and leaving it in makes the report name it.
        retractRoleGuessesBeatenByClassEvidence();
        // Before the generic clash, which would otherwise report the same document without
        // mentioning that an inverse is what forced the object reading.
        //
        // Once is enough, and a second call after propagation was tried and removed: a
        // conflict that only propagation connects travels along a sub-property edge or an
        // equivalence, and both of those are refused by their own reporters first — naming
        // the line the author has to change rather than the inverse two lines below it. The
        // suite is unchanged by removing the later call, which is what says it was dead.
        reportInvertedDataProperty();
        // Before anything is propagated: a contradiction in the direct evidence has to be
        // reported from the evidence itself, because propagation resolves it silently.
        reportKindConflicts();

        // Equivalence groups first, and to a fixpoint, because they chain: `d ≡ e` with
        // `e ≡ f` elsewhere makes all three one kind. Equivalence holds within a kind, so
        // evidence on any member settles every member — and two members with opposite
        // evidence is a contradiction in the document, not something to resolve by guessing.
        boolean settled = true;
        while (settled) {
            settled = false;
            for (KindGroup kindGroup : sameKindGroups) {
                Set<String> group = kindGroup.names;
                String dataMember = null;
                String objectMember = null;
                Findings.Finding dataFound = null;
                Findings.Finding objectFound = null;
                for (String name : group) {
                    Findings.Finding d =
                        findings.firmestOf(name, Findings.Kind.DATA_PROPERTY);
                    // Discounting the predicate-filler evidence, exactly as
                    // reportKindConflicts does. `∃p.somePredicate` records object evidence
                    // against p because the filler parses as a class; a predicate says
                    // nothing about the kind of the role in front of it. Judged here and
                    // not there, `p ⊑ᵣ q` rejected documents that `p ⊑ q` accepted.
                    // Only object findings can come from a filler, so only this one is
                    // filtered.
                    Findings.Finding o = findings.firmestOf(
                        name, Findings.Kind.OBJECT_PROPERTY, f -> fromPredicateFiller(name, f));
                    if (d != null && d.certainty.isEvidence()) {
                        dataMember = name;
                        dataFound = d;
                    }
                    if (o != null && o.certainty.isEvidence()) {
                        objectMember = name;
                        objectFound = o;
                    }
                }
                if (dataFound != null && objectFound != null) {
                    throw new DLESemanticException(
                        "this " + kindGroup.construct + " relates " + objectMember
                            + ", an object property on line " + objectFound.line + ", to "
                            + dataMember + ", a data property on line " + dataFound.line
                            + ". It holds between properties of one kind.",
                        Math.max(objectFound.line, dataFound.line), 0);
                }
                // Nothing in the group is a property, so it is about classes.
                if (dataFound == null && objectFound == null) continue;
                boolean isData = dataFound != null;
                int line = isData ? dataFound.line : objectFound.line;
                Findings.Kind reached = isData
                    ? Findings.Kind.DATA_PROPERTY : Findings.Kind.OBJECT_PROPERTY;
                for (String name : group) {
                    if (mustBeClass.contains(name)) continue;
                    if (isData) {
                        settled |= dataPropertyNames.add(name);
                        settled |= objectPropertyNames.remove(name);
                    } else {
                        settled |= objectPropertyNames.add(name);
                    }
                    // Reached across the group, so it is propagation rather than a
                    // position of its own — which is what keeps it from being read later as
                    // firm evidence that could contradict something.
                    if (!findings.hasEvidenceFor(name, reached)) {
                        findings.record(name, reached, Findings.Certainty.PROPAGATED, line);
                        settled = true;
                    }
                }
            }
        }

        // Phase 1: propagate mustBeClass upward through sub-property chains.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> e : subPropertyPairs.entrySet()) {
                if (mustBeClass.contains(e.getKey())) {
                    for (String sup : e.getValue()) {
                        if (mustBeClass.add(sup)) {
                            Findings.Finding source =
                                findings.firmestOf(e.getKey(), Findings.Kind.CLASS);
                            findings.record(sup, Findings.Kind.CLASS,
                                Findings.Certainty.PROPAGATED,
                                source == null ? 0 : source.line);
                            changed = true;
                        }
                    }
                }
            }
        }
        // Phase 2: propagate role classifications, stopping at mustBeClass nodes.
        changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> e : subPropertyPairs.entrySet()) {
                String sub = e.getKey();
                for (String sup : e.getValue()) {
                    // Upward (sub → sup) stops at a name that names a class: that is where
                    // the role hierarchy ends and the concept hierarchy begins.  Downward
                    // (sup → sub) crosses it, because being the parent of roles is what makes
                    // such a name a pun — whatever else it is, its sub-names are roles.
                    //
                    // The consequence, deliberate but worth knowing: *every* name below a
                    // punned name becomes a role, including one that was meant as a class.
                    // Right for SNOMED CT, whose punned roots have none but roles beneath
                    // them; wrong for a pun with concept children, which DLe cannot express.
                    //
                    // Data classification is definitive — maintain mutual exclusivity.
                    // The guards match the object-property rules below. They used not to,
                    // and data-ness crossed every barrier: a name the document had stated
                    // to be an object property, or had used where only a class can go, was
                    // overwritten and the document then failed to parse.
                    //
                    // That includes the case guess on the downward edge. It was applied only
                    // to object-property puns, so `Upper ⊑ pun` kept Upper a class under a
                    // punned object property and silently made it a data property under a
                    // punned data one — the same document, the same shape, two answers.
                    // Neither direction may cross a name the document has already forced
                    // to be an object property. Data propagation used to override that, so
                    // `∃x.Wheel ⊑ Car` with `x ⊑ s` and `s ⊑ owl:topDataProperty` quietly
                    // made x a data property and then complained that Wheel was not a
                    // datatype — blaming the filler for a conflict two lines away. Left
                    // alone, x stays an object property, s stays a data one, and the pair
                    // is reported for what it is: a sub-property axiom across the two
                    // hierarchies, which OWL has no way to express.
                    // Propagation reads the *findings*, not the sets. A name is only a
                    // source of a kind when something in the document evidenced it: a
                    // position, a statement, or an earlier propagation step. Set membership
                    // is weaker than that, because the case convention writes into the sets
                    // on a guess, and a guess carried across an edge and stamped PROPAGATED
                    // becomes indistinguishable from evidence — which is how a guessed
                    // parent came to outrank a stated child and refuse a sound document.
                    if (findings.hasEvidenceFor(sub, Findings.Kind.DATA_PROPERTY)
                            && !mustBeClass.contains(sup)
                            && !explicitRole.contains(sup)
                            && !findings.hasEvidenceFor(sup, Findings.Kind.OBJECT_PROPERTY)) {
                        changed |= propagateKind(sub, sup, Findings.Kind.DATA_PROPERTY);
                    }
                    if (findings.hasEvidenceFor(sup, Findings.Kind.DATA_PROPERTY)
                            && !mustBeClass.contains(sub)
                            && !explicitRole.contains(sub)
                            && !findings.hasEvidenceFor(sub, Findings.Kind.OBJECT_PROPERTY)
                            && !(mustBeClass.contains(sup) && looksLikeAClass(sub))) {
                        changed |= propagateKind(sup, sub, Findings.Kind.DATA_PROPERTY);
                    }
                    // Annotation-ness travels the same edges, and for the same reason: OWL
                    // has SubAnnotationPropertyOf, so `ap ⊑ bp` between two annotation
                    // properties is an axiom, and DLe writes it exactly as it writes the
                    // object one. Only one side is ever established by a position — `@ann`,
                    // `domain` or `range` — so without this the other side stayed a guessed
                    // object property and the pair punned the name across two kinds.
                    //
                    // Blocked by real object or data evidence on either side: that is a
                    // mixed-hierarchy document, reported as one rather than resolved here.
                    if (annotationPropertyNames.contains(sub)
                            && roleFindingOtherThanAGuess(sup) == null
                            && !mustBeClass.contains(sup)) {
                        changed |= annotationPropertyNames.add(sup);
                    }
                    if (annotationPropertyNames.contains(sup)
                            && roleFindingOtherThanAGuess(sub) == null
                            && !mustBeClass.contains(sub)) {
                        changed |= annotationPropertyNames.add(sub);
                    }
                    // Object property propagation is blocked at mustBeClass nodes.
                    if (findings.hasEvidenceFor(sub, Findings.Kind.OBJECT_PROPERTY)
                            && !dataPropertyNames.contains(sup)
                            && !mustBeClass.contains(sup))
                        changed |= propagateKind(sub, sup, Findings.Kind.OBJECT_PROPERTY);
                    if (findings.hasEvidenceFor(sup, Findings.Kind.OBJECT_PROPERTY)
                            && !dataPropertyNames.contains(sub)
                            && !mustBeClass.contains(sub)
                            && !(mustBeClass.contains(sup) && looksLikeAClass(sub)))
                        changed |= propagateKind(sup, sub, Findings.Kind.OBJECT_PROPERTY);
                }
            }
        }
        // A name the document uses as an annotation property is not an object or data
        // property, whatever a default put in those sets. Anything with real object or data
        // evidence is left alone, so the conflict below still reports it as a contradiction
        // rather than having it quietly resolved here.
        for (String name : annotationPropertyNames) {
            if (findings.hasEvidenceFor(name, Findings.Kind.OBJECT_PROPERTY)
                    || findings.hasEvidenceFor(name, Findings.Kind.DATA_PROPERTY)) {
                continue;   // reported as the contradiction it is, by the rule below
            }
            // Any role finding at all, not only an evidenced one. `Func(x)` does not pin a
            // kind — functionality has both forms — so it records DEFAULTED, which is not
            // evidence and so never conflicted. But an annotation property cannot be
            // functional in either kind: OWL keeps all three property IRI sets disjoint. The
            // object *default* was beating the annotation position, and the result was a
            // document declaring x as a functional object property and an annotation
            // property together, at exit 0.
            // Any role finding except a guess. A guess comes from the spelling alone and is
            // not a use of the name, so `ap \u2291 bp` — where the case convention guesses both
            // to be roles — must not be read as a contradiction; annotation-ness propagates
            // along that edge instead, below. What must be caught is a real role position,
            // including `Func(x)`, which records DEFAULTED because functionality has both
            // kinds and so pins neither.
            Findings.Finding role = roleFindingOtherThanAGuess(name);
            if (role != null) {
                Findings.Finding annotation =
                    findings.firmestOf(name, Findings.Kind.ANNOTATION_PROPERTY);
                throw new DLESemanticException(
                    name + " is used as an annotation property on line "
                        + (annotation == null ? 0 : annotation.line)
                        + " and as " + role.kind.description() + " on line " + role.line
                        + ". OWL keeps the three kinds of property in separate sets, so one"
                        + " IRI cannot be more than one of them.",
                    Math.max(annotation == null ? 0 : annotation.line, role.line), 0);
            }
            objectPropertyNames.remove(name);
            dataPropertyNames.remove(name);
        }

        // And again, now that propagation has run. The first call sees only what the document
        // says directly, which is what lets a diagnostic name a position; but a conflict can
        // also be *reached* — a data property propagated up a chain onto a name an @ann had
        // already made an annotation property. Those went unreported entirely, and the
        // document went out of the OWL 2 DL profile at exit 0. Propagation records what it
        // reached as PROPAGATED, which is evidence, so the same rule catches it.
        reportKindConflicts();
    }

    static final String OWL_NS = "http://www.w3.org/2002/07/owl#";
    /**
     * OWL 2's top data range: every datatype lies beneath it.
     *
     * <p>Which is what makes {@code T \u2291 rdfs:Literal} the datatype counterpart of
     * {@code C \u2291 \u22a4} and {@code r \u2291 owl:topObjectProperty} \u2014 a tautology, and so a
     * statement about a name's kind that costs nothing semantically.
     *
     * <p>Unlike the two property markers it is not also an axiom: OWL has no datatype
     * subsumption, only {@code DatatypeDefinition}, which is an equivalence. So there is
     * nothing for the reader to produce and nothing to filter out afterwards \u2014 the
     * statement is consumed whole into a declaration, and a round trip through DLe cannot
     * gain an axiom from it the way the property markers can.
     */
    static final String RDFS_LITERAL_IRI = "http://www.w3.org/2000/01/rdf-schema#Literal";
    /** {@code rdfs:Datatype}, the metaclass a datatype declaration asserts membership of. */
    static final String RDFS_DATATYPE_IRI = "http://www.w3.org/2000/01/rdf-schema#Datatype";

    private static final String TOP_OBJECT_PROPERTY_IRI = OWL_NS + "topObjectProperty";
    private static final String TOP_DATA_PROPERTY_IRI   = OWL_NS + "topDataProperty";

    /**
     * Whether a name resolves to one of the OWL top properties, making {@code X ⊑ name} a
     * declaration that X is a role rather than an ordinary sub-property axiom.
     *
     * <p>Unambiguous because no document says it for any other reason: every object property
     * is a sub-property of {@code owl:topObjectProperty} already, so the statement carries no
     * information except the one it is being used to carry.
     *
     * <p>Resolved to an IRI rather than compared as text.  Matching the spelling fails both
     * ways round: it misses {@code o:topObjectProperty} where the document binds the OWL
     * namespace to {@code o:}, and it wrongly claims {@code owl:topObjectProperty} where the
     * document has bound {@code owl:} to something else — silently destroying a real axiom.
     *
     * @return the top property's IRI if it is one, else null
     */
    @Nullable
    private String topPropertyIri(String name) {
        String iri = resolve(name);
        if (TOP_OBJECT_PROPERTY_IRI.equals(iri) || TOP_DATA_PROPERTY_IRI.equals(iri)) {
            return iri;
        }
        return null;
    }

    /** Expands a name to an IRI, or null if its prefix is undeclared. */
    @Nullable
    /**
     * A name's full IRI, or null when no declared prefix covers it.
     *
     * <p>A bare name resolves against the default prefix. It used to resolve to nothing,
     * which was invisible in the ordinary case — a bare name in the document's own namespace
     * is not a datatype either way — but wrong whenever the default namespace is one that
     * matters: with {@code @prefix : <http://www.w3.org/2001/XMLSchema#>}, the bare
     * {@code string} is {@code xsd:string} and was not recognised as a datatype at all.
     */
    private String resolve(String name) {
        int colon = name.indexOf(':');
        if (colon < 0) {
            String base = prefixes.get(":");
            return base == null ? null : base + name;
        }
        String prefix = name.substring(0, colon + 1);
        String base = prefixes.get(prefix);
        if (base == null) {
            // Not registered into this map: it never reaches the writer, so there is
            // nothing here to record. The visitor's map is what decides the output.
            base = WELL_KNOWN_PREFIXES.get(prefix);
        }
        return base == null ? null : base + name.substring(colon + 1);
    }

    /** The XSD namespace, whose members are datatypes however their names are spelled. */
    private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";
    static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";


    /**
     * Whether the case convention offers this name as a role.
     *
     * <p>The convention is about the local part: {@code ex:hasPart} names a role as plainly
     * as {@code hasPart} does. It used to be applied only to bare names, on the grounds that
     * "the prefix letter carries no information about the local resource type" — true of the
     * letter, but it threw away the local part along with it. A prefixed property hierarchy
     * was therefore read as a class hierarchy, losing both declarations and the axiom.
     *
     * <p>The exception is a datatype, because a datatype is not a class and is not a role,
     * and the standard ones are spelled in lower case. A resolved IRI is needed rather than
     * the text, since a document may bind {@code xsd:} elsewhere or reach the XSD namespace
     * under another prefix.
     *
     * <p>{@link DLESyntaxStorerBase} mirrors this to decide when to state a kind. The two
     * disagreeing is what the kind statements are for, so they share this one method.
     */
    static boolean caseSuggestsRole(String name, @Nullable String resolvedIri) {
        if (isDatatypeIri(resolvedIri)) return false;
        int colon = name.lastIndexOf(':');
        String local = colon < 0 ? name : name.substring(colon + 1);
        return !local.isEmpty() && Character.isLowerCase(local.charAt(0));
    }

    /**
     * The reader's own view of the name, resolving it with this document's prefixes.
     *
     * <p>Also excludes a datatype the *document* defines, which the static form cannot see:
     * it is given a resolved IRI and the built-in list, and {@code datatypeNames} is instance
     * state. So {@code code \u2261 [xsd:string \u2293 [minLength 3]]} followed by
     * {@code code \u2291 thing} guessed {@code code} to be a role on its spelling, and the
     * name ended up declared as both a datatype and an object property.
     */
    private boolean caseSuggestsRole(String name) {
        if (isDataTypeName(name)) return false;
        return caseSuggestsRole(name, resolve(name));
    }

    /**
     * Whether a name's local part begins with an upper-case letter, as a guess of last resort.
     *
     * <p>Long-standing DL practice: concepts are capitalised, roles are not. It is consulted
     * in exactly one place — the downward edge of role propagation, and there only when the
     * name above is <em>punned</em>, so that both readings are genuinely available.
     *
     * <p>That restriction matters. Below a punned name a capitalised child is ambiguous, and
     * without the guess a concept there is silently converted into a role and leaves the
     * class signature. Below an ordinary role there is no ambiguity — a pure role has no
     * class reading to offer — so the child must be a role whatever its case, and applying
     * the guess there turned {@code IsPartOf ⊑ hasPart} into a class subsumption. PascalCase
     * role names are a normal choice and nothing should punish them.
     *
     * <p>SNOMED CT is unaffected either way: its identifiers are numeric and carry no case
     * signal, so its attribute children cross downward as they must.
     *
     * <p>It must never override evidence. An earlier revision used it as a barrier on the
     * <em>upward</em> edge as well, where a capitalised object property already used in a
     * restriction was definitively a role, and the guess invented a pun and refiled its
     * sub-property axiom as a subsumption.
     */
    private static boolean looksLikeAClass(String name) {
        int colon = name.lastIndexOf(':');
        String local = colon < 0 ? name : name.substring(colon + 1);
        return !local.isEmpty() && Character.isUpperCase(local.charAt(0));
    }

    /**
     * Whether the class hierarchy is where this name belongs, blocking role classification
     * from travelling further up.
     *
     * <p>{@code mustBeClass} is the barrier, and it is populated by ordinary use: a name in a
     * position only a class can occupy, including the {@code X ⊑ ⊤} that states a class.
     * That is what stops a punned name dragging the concepts above it into the role
     * hierarchy, and it predates the kind statements.
     *
     * <p>The case of the name is deliberately <em>not</em> consulted here. An earlier revision
     * treated a capitalised name as a barrier, which overrode direct evidence: a capitalised
     * object property used in a restriction — {@code HasPart}, {@code Broader} — was
     * definitively a role, and the convention invented a pun and refiled its sub-property
     * axiom as a subsumption. It also bought nothing: removing it leaves the SNOMED CT
     * classification byte-identical, because {@code mustBeClass} was already doing the work.
     * The convention still governs what the <em>writer</em> must state, which is where a
     * guess is appropriate, and nothing downstream has to trust it.
     */
    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Rejects documents that parse but cannot be expressed in OWL.
     *
     * <p>Run after {@link #propagatePropertyTypes()}, because a name can become a
     * data property indirectly — through a sub-property axiom — and the conflict
     * is only visible once classification has settled.
     *
     * <p>The one conflict checked here is a data property used as an inverse
     * role. It is worth a dedicated diagnostic because the failure was otherwise
     * an {@code IllegalStateException} escaping the axiom visitor, which told the
     * author nothing about what was wrong with their document.
     */
    void validate() {
        // An inverse role with a datatype filler: the contradiction is in the one
        // expression, so no propagation is needed to see it.
        for (Map.Entry<String, DLESyntaxParser.PropertyExprContext> use
                : datatypeFilledInverse.entrySet()) {
            throw inverseOfDataProperty(use.getKey(), use.getValue());
        }
    }

    /**
     * An inverse applied to a name the document uses as a data property.
     *
     * <p>Separate from the single-expression case above because the two halves may be in
     * different axioms, and only connected once sub-property classifications have
     * propagated — so this has to run after propagation, and before the generic kind clash,
     * which would otherwise report the same document without mentioning the inverse at all.
     */
    private void reportInvertedDataProperty() {
        for (Map.Entry<String, DLESyntaxParser.PropertyExprContext> use
                : invertedRoleUse.entrySet()) {
            if (dataPropertyNames.contains(use.getKey())) {
                throw inverseOfDataProperty(use.getKey(), use.getValue());
            }
        }
    }

    private static DLESemanticException inverseOfDataProperty(
            String name, DLESyntaxParser.PropertyExprContext where) {
        return DLESemanticException.at(where,
            "'" + name + "' is used as an inverse role, but it is a data property. "
                + "A data property cannot have an inverse: that would put a literal "
                + "in the subject position of a triple. Either give '" + name
                + "' a class as its range so it is an object property, or drop the "
                + "inverse marker.");
    }

    private void classifyRestriction(DLESyntaxParser.PropertyExprContext propCtx,
                                     DLESyntaxParser.PrimaryContext fillerCtx) {
        boolean data = isDataPrimary(fillerCtx);
        classifyProp(propCtx, data, data || !isTopFiller(Parens.atomOf(fillerCtx)),
            primaryBareName(fillerCtx));
        // Non-data fillers are class expressions; seed mustBeClass so phase-1 propagation
        // can mark the full concept-hierarchy chain before role propagation runs.
        if (!data) {
            String fillerName = primaryBareName(fillerCtx);
            if (fillerName != null) {
                markClass(fillerName, Findings.Certainty.POSITIONAL,
                    propCtx.start.getLine());
            }
        }
    }

    private void classifyFromClassExpr(DLESyntaxParser.PropertyExprContext propCtx,
                                       DLESyntaxParser.ClassExprContext fillerCtx) {
        boolean data = isDataClassExpr(fillerCtx);
        classifyProp(propCtx, data, data || !isTopFiller(Parens.atomOf(fillerCtx)),
            singleBareName(fillerCtx));
        if (!data) {
            String fillerName = singleBareName(fillerCtx);
            if (fillerName != null) {
                markClass(fillerName, Findings.Certainty.POSITIONAL,
                    propCtx.start.getLine());
            }
        }
    }

    private void classifyProp(DLESyntaxParser.PropertyExprContext propCtx, boolean isData) {
        classifyProp(propCtx, isData, false);
    }

    /**
     * Classifies a property occurrence, recording evidence only when the position pins it.
     *
     * <p>{@code pinsKind} is separate from {@code isData} on purpose. Several callers pass
     * {@code isData = false} as a <em>default</em> rather than a finding: an unqualified
     * cardinality has no filler to inspect, and a multi-role predicate restriction's filler
     * is a predicate, which says nothing about the roles. Above all, the domain idiom
     * {@code ∃p.⊤ ⊑ C} has {@code ⊤} as its filler, and {@code ⊤} is kind-neutral — the
     * wildlife corpus writes exactly that for a data property, immediately above the range
     * that proves it is one. Treating those defaults as evidence made the conflict check
     * reject three perfectly good documents.
     */
    private void classifyProp(DLESyntaxParser.PropertyExprContext propCtx, boolean isData,
                              boolean pinsKind) {
        classifyProp(propCtx, isData, pinsKind, null);
    }

    private void classifyProp(DLESyntaxParser.PropertyExprContext propCtx, boolean isData,
                              boolean pinsKind, @Nullable String fillerName) {
        String name = PropertyExprs.coreNameText(propCtx);
        boolean inverse = PropertyExprs.isInverse(propCtx);
        if (pinsKind || inverse) {
            // An inverse is object-only whatever the filler, which is evidence in itself.
            recordKindEvidence(name, isData && !inverse, propCtx.start.getLine());
            if (!isData && fillerName != null) {
                objectEvidenceFiller.putIfAbsent(name, fillerName);
                objectEvidenceFillerByLine
                    .computeIfAbsent(name, k -> new LinkedHashMap<>())
                    .putIfAbsent(propCtx.start.getLine(), fillerName);
            }
        }
        if (PropertyExprs.isInverse(propCtx)) {
            // Inverse properties are always object properties
            objectPropertyNames.add(name);
            invertedRoleUse.putIfAbsent(name, propCtx);
            if (isData) datatypeFilledInverse.putIfAbsent(name, propCtx);
        } else {
            if (isData) {
                // Data classification is definitive — remove any prior object classification.
                dataPropertyNames.add(name);
                objectPropertyNames.remove(name);
            } else if (!dataPropertyNames.contains(name)) {
                // Only classify as object if not already established as data. Recorded as
                // DEFAULTED when the position did not pin the kind: `≥2 r` and `∃r.⊤ ⊑ C`
                // say "a role" and not which, and the fallback is object property. Saying so
                // is what stops it being mistaken for evidence later.
                objectPropertyNames.add(name);
                findings.record(name, Findings.Kind.OBJECT_PROPERTY,
                    pinsKind ? Findings.Certainty.POSITIONAL : Findings.Certainty.DEFAULTED,
                    propCtx.start.getLine());
            }
        }
    }

    /*
     * A note on what is deliberately *not* inferred.
     *
     * A single-role restriction filler used to be taken for a predicate reference when its
     * name was lower-case and not already known to be a property. That destroyed any class
     * whose name broke the convention — {@code A ⊑ ∃r.lowerC} built the skolem class
     * {@code dle:E_lowerC_…} and discarded both the class and the property, with the document
     * loading cleanly (#37) — and it was the order dependence in #27 besides, because it read
     * the property sets while the scan was still filling them.
     *
     * <p>Both faults were the guess, not the mechanism. A predicate is always declared, by
     * {@code ≝} or by a multi-role reference whose comma makes it unambiguous, and those are
     * recorded by {@code visitPredicateDefinition} and the multi-role visitors. Nothing here
     * needs to be guessed, so nothing is.
     */

    /**
     * Records every datatype the document defines, before anything reads the answer.
     *
     * <p>A separate sweep, and it has to be: a restriction is classified as the scan passes
     * it, so a definition further down the file would not have been seen yet. Doing this
     * inside the main scan gave {@code ⊤ ⊑ ∀d.MyType} one answer above its definition and
     * another below it — the same order dependence just removed from predicates (#27), and it
     * would have been careless to reintroduce it here.
     *
     * <p>Only {@code name ≡ <data range>} is looked for. A data range on one side cannot be a
     * class equivalence, so the shape is unambiguous without knowing anything else yet.
     */
    void collectDatatypeDefinitions(org.antlr.v4.runtime.tree.ParseTree tree) {
        // Prefixes first. Every judgement below resolves a name, and this pass runs before
        // the main scan, which is where prefix declarations were being recorded — so a
        // document that rebinds `xsd:` elsewhere had its own `xsd:notAType` resolved against
        // the real XSD namespace and called a datatype. Resolution cannot depend on how far
        // down the file the reader has got.
        collectPrefixes(tree);
        // Then to a fixpoint, because the walk reads the set it is filling: isDataClassExpr
        // asks isDataTypeName, so `Alias \u2261 Code` is only recognised once `Code` is known.
        // One pass in document order gave a different answer for every ordering of the same
        // statements — `A1 \u2261 xsd:string / A2 \u2261 A1 / A3 \u2261 A2` found three
        // datatypes, two, or one across the six permutations, and the pass that found fewest
        // went on to declare a datatype as a class. This pre-pass exists to remove an order
        // dependence, so it must not have one of its own.
        int before;
        do {
            before = datatypeNames.size();
            collectDatatypeDefinitionsOnce(tree);
        } while (datatypeNames.size() > before);
    }

    /** Records every prefix declaration in the tree, wherever it appears. */
    private void collectPrefixes(org.antlr.v4.runtime.tree.ParseTree tree) {
        if (tree instanceof DLESyntaxParser.PrefixDeclContext) {
            visitPrefixDecl((DLESyntaxParser.PrefixDeclContext) tree);
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectPrefixes(tree.getChild(i));
        }
    }

    private void collectDatatypeDefinitionsOnce(org.antlr.v4.runtime.tree.ParseTree tree) {
        if (tree instanceof DLESyntaxParser.SubClassAxiomContext) {
            DLESyntaxParser.SubClassAxiomContext sub =
                (DLESyntaxParser.SubClassAxiomContext) tree;
            String lhs = singleBareName(sub.classExpr(0));
            String rhs = singleBareName(sub.classExpr(1));
            if (lhs != null && rhs != null && RDFS_LITERAL_IRI.equals(resolve(rhs))) {
                markDatatype(lhs, sub.start.getLine());
            }
        }
        // `T : rdfs:Datatype` — the assertion spelling of the same declaration, and the
        // one a reader reaches for when saying what kind of thing a name is. Collected
        // here with the others, so a use of T above this line resolves as it does below.
        if (tree instanceof DLESyntaxParser.ClassAssertionAxiomContext) {
            DLESyntaxParser.ClassAssertionAxiomContext assertion =
                (DLESyntaxParser.ClassAssertionAxiomContext) tree;
            String cls = singleBareName(assertion.classExpr());
            if (cls != null && RDFS_DATATYPE_IRI.equals(resolve(cls))) {
                markDatatype(assertion.name().getText(), assertion.start.getLine());
            }
        }
        if (tree instanceof DLESyntaxParser.EquivAxiomContext) {
            List<DLESyntaxParser.ClassExprContext> operands =
                ((DLESyntaxParser.EquivAxiomContext) tree).classExpr();
            for (int i = 0; i < operands.size(); i++) {
                String bareName = singleBareName(operands.get(i));
                if (bareName == null || isDatatypeIri(resolve(bareName))) continue;
                for (int j = 0; j < operands.size(); j++) {
                    if (j != i && isDataClassExpr(operands.get(j))) {
                        datatypeNames.add(bareName);
                        // DECLARED: the document defines it, which outranks any built-in
                        // list and any guess about its name.
                        findings.record(bareName, Findings.Kind.DATATYPE,
                            Findings.Certainty.DECLARED,
                            ((DLESyntaxParser.EquivAxiomContext) tree).start.getLine());
                    }
                }
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectDatatypeDefinitionsOnce(tree.getChild(i));
        }
    }

    /** True if the primary is an atom that looks like a data range. */
    private boolean isDataPrimary(DLESyntaxParser.PrimaryContext ctx) {
        // Through the complement, because `¬` is as happy over a data range as over a
        // class: `∃d.¬xsd:string` says d is a data property just as plainly as
        // `∃d.xsd:string` does. Stopping at the `¬` classified d as an object property,
        // and the document then contradicted its own range statement.
        // On the unwrapped primary, because the writer parenthesises it:
        // `∃d.(¬xsd:string)`. Parens.atomOf unwraps first and then finds no atom, so
        // testing the raw context missed every form the writer actually produces.
        DLESyntaxParser.PrimaryContext unwrapped = Parens.unwrap(ctx);
        if (unwrapped instanceof DLESyntaxParser.ComplementContext) {
            return isDataPrimary(((DLESyntaxParser.ComplementContext) unwrapped).primary());
        }
        var atom = Parens.atomOf(ctx);
        return atom != null && isDataAtom(atom);
    }

    /**
     * True if a classExpr looks like a data range (single atom, or a union/
     * intersection of data ranges).
     */
    private boolean isDataClassExpr(DLESyntaxParser.ClassExprContext ctx) {
        if (ctx instanceof DLESyntaxParser.UnionOfContext) {
            var u = (DLESyntaxParser.UnionOfContext) ctx;
            return isDataClassExpr(u.classExpr()) && isDataIntersectionExpr(u.intersectionExpr());
        }
        if (!(ctx instanceof DLESyntaxParser.IntersectionWrapContext)) return false;
        return isDataIntersectionExpr(((DLESyntaxParser.IntersectionWrapContext) ctx).intersectionExpr());
    }

    private boolean isDataIntersectionExpr(DLESyntaxParser.IntersectionExprContext inter) {
        if (inter instanceof DLESyntaxParser.IntersectionOfContext) {
            var iof = (DLESyntaxParser.IntersectionOfContext) inter;
            return isDataIntersectionExpr(iof.intersectionExpr()) && isDataPrimary(iof.primary());
        }
        if (inter instanceof DLESyntaxParser.PrimaryWrapContext) {
            return isDataPrimary(((DLESyntaxParser.PrimaryWrapContext) inter).primary());
        }
        return false;
    }

    private boolean isDataAtom(DLESyntaxParser.AtomContext atom) {
        if (atom instanceof DLESyntaxParser.NameAtomContext) {
            String name = ((DLESyntaxParser.NameAtomContext) atom).name().getText();
            return isDataTypeName(name);
        }
        if (atom instanceof DLESyntaxParser.OneOfAtomContext) {
            // DataOneOf if any element is a literal
            return ((DLESyntaxParser.OneOfAtomContext) atom).oneOfList().oneOfElem().stream()
                .anyMatch(e -> e instanceof DLESyntaxParser.LiteralElemContext);
        }
        // () is an empty data range
        if (atom instanceof DLESyntaxParser.EmptyAtomContext) return true;
        // [datatype ⊓ [facet ...]] is a datatype restriction
        if (atom instanceof DLESyntaxParser.DataRangeAtomContext) return true;
        // xsd:integer[≥1 ⊓ ≤5] compact numeric restriction
        if (atom instanceof DLESyntaxParser.RestrictedDatatypeAtomContext) return true;
        // (xsd:integer ⊔ xsd:string) parenthesised union/intersection of data ranges
        if (atom instanceof DLESyntaxParser.ParenAtomContext) {
            return isDataClassExpr(((DLESyntaxParser.ParenAtomContext) atom).classExpr());
        }
        return false;
    }

    /** The datatypes outside the XSD namespace, by IRI. */
    private static final Set<String> NON_XSD_DATATYPES = Set.of(
        RDF_NS + "PlainLiteral", RDF_NS + "langString", RDF_NS + "dirLangString",
        RDF_NS + "HTML", RDF_NS + "XMLLiteral", RDF_NS + "JSON",
        RDFS_NS + "Literal",
        OWL_NS + "rational", OWL_NS + "real");

    /**
     * Whether a resolved IRI names an OWL datatype.
     *
     * <p>The single answer to that question. There used to be two, and they disagreed in
     * both directions. This one is keyed on the resolved IRI; the other was keyed on the
     * text — {@code name.startsWith("xsd:")} plus a switch on seven CURIE spellings — so:
     *
     * <ul>
     * <li>{@code owl:real} and {@code owl:rational} were excluded from the case convention
     *     as datatypes but were not recognised <em>as</em> datatypes, so they came out
     *     classes. A valid {@code DataPropertyRange(:ratio owl:real)} was written
     *     {@code ⊤ ⊑ ∀ratio.owl:real} by this very tool and read back as an
     *     ObjectPropertyRange — a round trip DLe itself broke.
     * <li>The XSD namespace under any other prefix went unrecognised, putting a datatype
     *     IRI in a class position, which OWL 2 DL forbids.
     * <li>A document rebinding {@code xsd:} elsewhere had its own names treated as
     *     datatypes.
     * </ul>
     */
    static boolean isDatatypeIri(@Nullable String resolvedIri) {
        return resolvedIri != null
            && (resolvedIri.startsWith(XSD_NS) || NON_XSD_DATATYPES.contains(resolvedIri));
    }

    /**
     * Where the findings and the name sets disagree, if anywhere.
     *
     * <p>Two representations of one thing can drift, and drift is what this whole area has
     * suffered from. Findings are the evidence; the sets are the resolution propagation
     * walks. They are supposed to agree on which names hold which kinds, and until the sets
     * are retired the cheapest guarantee of that is to check it.
     *
     * <p>Reported as descriptions rather than thrown, so a test can assert the whole picture
     * at once instead of failing on the first name.
     *
     * @return one line per disagreement, empty when they agree
     */
    List<String> findingsDisagreements() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        findings.names().forEach(seen::add);
        seen.addAll(objectPropertyNames);
        seen.addAll(dataPropertyNames);
        seen.addAll(mustBeClass);
        seen.addAll(datatypeNames);
        for (String name : seen) {
            check(out, name, Findings.Kind.OBJECT_PROPERTY, objectPropertyNames);
            check(out, name, Findings.Kind.DATA_PROPERTY, dataPropertyNames);
            check(out, name, Findings.Kind.CLASS, mustBeClass);
            check(out, name, Findings.Kind.DATATYPE, datatypeNames);
        }
        return out;
    }

    private void check(List<String> out, String name, Findings.Kind kind,
                       java.util.Set<String> resolved) {
        boolean inSet = resolved.contains(name);
        boolean expected = kind.isProperty()
            // The three property kinds compete, so only the firmest holds. A superseded
            // finding is not drift — a DEFAULTED object guess beneath POSITIONAL data
            // evidence is the model working.
            ? kind == firmestPropertyKind(name)
            // A class or a datatype does not compete with a property: that is a pun.
            : findings.of(name).stream().anyMatch(f -> f.kind == kind);
        if (inSet && !expected) {
            out.add(name + ": in the " + kind + " set, but the findings say "
                + findings.of(name));
        } else if (!inSet && expected) {
            out.add(name + ": findings say " + kind + " but it is not in that set ("
                + findings.of(name) + ")");
        }
    }

    /** The one property kind a name resolves to, or null if it has no property finding. */
    @Nullable
    private Findings.Kind firmestPropertyKind(String name) {
        Findings.Finding best = null;
        for (Findings.Finding f : findings.of(name)) {
            if (!f.kind.isProperty()) continue;
            if (best == null || f.certainty.compareTo(best.certainty) > 0) best = f;
        }
        return best == null ? null : best.kind;
    }

    /**
     * Records that the document has said outright that this name is a datatype.
     *
     * <p>STATED, the firmest tier: a statement beats every position and anything propagation
     * can reach, which is the whole point of writing one.
     */
    private void markDatatype(String name, int line) {
        datatypeNames.add(name);
        findings.record(name, Findings.Kind.DATATYPE, Findings.Certainty.STATED, line);
    }

    /** Whether a name, as written in the source, denotes a datatype in this document. */
    boolean isDataTypeName(String name) {
        String iri = resolve(name);
        return datatypeNames.contains(name)
            || (iri != null && importedDatatypeIris.contains(iri))
            || isDatatypeIri(iri);
    }

    /**
     * If a classExpr is just a single bare name (name atom with no union/
     * intersection/restriction), returns that name text; otherwise null.
     */
    private String singleBareName(DLESyntaxParser.ClassExprContext ctx) {
        // Parens.atomOf, not a hand-rolled unwrap: the axiom visitor's loneName uses it, and
        // the two must agree. They did not, so `X ⊑ (owl:topObjectProperty)` was consumed as
        // a kind statement by the visitor while staying invisible here — the classifier and
        // the axiom builder then disagreed about the same name.
        var atom = Parens.atomOf(ctx);
        if (!(atom instanceof DLESyntaxParser.NameAtomContext)) return null;
        return ((DLESyntaxParser.NameAtomContext) atom).name().getText();
    }

    /**
     * If classExpr is a flat intersection of bare names only (no restrictions,
     * unions, or other structure), returns those names; otherwise null.
     */
    private List<String> allIntersectedBareNames(DLESyntaxParser.ClassExprContext ctx) {
        if (!(ctx instanceof DLESyntaxParser.IntersectionWrapContext)) return null;
        var inter = ((DLESyntaxParser.IntersectionWrapContext) ctx).intersectionExpr();
        List<String> names = new ArrayList<>();
        return collectIntersectionNames(inter, names) ? names : null;
    }

    private boolean collectIntersectionNames(DLESyntaxParser.IntersectionExprContext inter,
                                             List<String> names) {
        if (inter instanceof DLESyntaxParser.PrimaryWrapContext) {
            String n = primaryBareName(((DLESyntaxParser.PrimaryWrapContext) inter).primary());
            if (n == null) return false;
            names.add(n);
            return true;
        }
        if (inter instanceof DLESyntaxParser.IntersectionOfContext) {
            var iof = (DLESyntaxParser.IntersectionOfContext) inter;
            String n = primaryBareName(iof.primary());
            if (n == null) return false;
            names.add(n);
            return collectIntersectionNames(iof.intersectionExpr(), names);
        }
        return false;
    }

    private String primaryBareName(DLESyntaxParser.PrimaryContext ctx) {
        var atom = Parens.atomOf(ctx);
        if (!(atom instanceof DLESyntaxParser.NameAtomContext)) return null;
        return ((DLESyntaxParser.NameAtomContext) atom).name().getText();
    }

    private boolean isBottomClassExpr(DLESyntaxParser.ClassExprContext ctx) {
        return Parens.atomOf(ctx) instanceof DLESyntaxParser.BottomAtomContext;
    }

    /** Returns the InversePropertyAtomContext if the classExpr is just a single name⁻, else null. */
    private DLESyntaxParser.InversePropertyAtomContext singleInverseAtom(DLESyntaxParser.ClassExprContext ctx) {
        var atom = Parens.atomOf(ctx);
        if (!(atom instanceof DLESyntaxParser.InversePropertyAtomContext)) return null;
        return (DLESyntaxParser.InversePropertyAtomContext) atom;
    }
}
