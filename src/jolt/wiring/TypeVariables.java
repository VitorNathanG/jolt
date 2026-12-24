package jolt.wiring;

import java.lang.classfile.Signature.RefTypeSig;
import java.lang.classfile.Signature.TypeParam;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** The type variables of a declaration. They hide those of the declaration around it that have the same names. */
record TypeVariables(List<TypeParam> declared, Optional<TypeVariables> around) {
    static final TypeVariables NONE = new TypeVariables(List.of(), Optional.empty());

    /** Those of the constructor or method, and of its class, which must not be an inner one. */
    static TypeVariables of(CompiledMethod method) {
        TypeVariables ofClass = new TypeVariables(method.owner().signature().typeParameters(), Optional.empty());
        return new TypeVariables(method.signature().typeParameters(), Optional.of(ofClass));
    }

    /** The variables among which the bounds of the variable are, as its declaration names them. */
    TypeVariables declaring(String name) {
        return find(name).isPresent() ? this : around.orElseThrow().declaring(name);
    }

    List<RefTypeSig> boundsOf(String name) { return boundsOf(find(name).orElseThrow()); }

    static List<RefTypeSig> boundsOf(TypeParam variable) {
        return Stream.concat(variable.classBound().stream(), variable.interfaceBounds().stream()).toList();
    }

    private Optional<TypeParam> find(String name) {
        return declared.stream().filter(variable -> variable.identifier().equals(name)).findFirst();
    }
}
