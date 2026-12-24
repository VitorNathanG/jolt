package jolt.wiring;

import java.lang.annotation.Annotation;
import java.util.function.Function;
import jolt.model.Position;
import jolt.source.DeclarationPlaces;
import jolt.source.DeclarationPlaces.MethodPlaces;
import jolt.source.DeclarationPlaces.Place;
import jolt.source.DeclarationPlaces.TypePlaces;

/** Finds the positions of compiled declarations. A method that the compiler added has that of its class. */
final class PositionReader {
    private final DeclarationPlaces places;

    PositionReader(DeclarationPlaces places) { this.places = places; }

    Position ofModule() { return position(places.ofModule()); }

    /** Where the compiler reports errors about a declaration. */
    Position nameOf(Declaration declaration) {
        return position(switch (declaration) {
            case CompiledClass type -> placesOf(type).keyword();
            case CompiledMethod method -> placeIn(method, MethodPlaces::name);
            case CompiledParameter parameter ->
                    placeIn(parameter.method(), method -> method.parameterName(parameter.index()));
            case CompiledComponent component -> placesOf(component.owner()).component(component.name());
        });
    }

    Position startOf(CompiledClass type) { return position(placesOf(type).start()); }

    /** The start of the type of a parameter, which follows its annotations and modifiers. */
    Position typeOf(CompiledParameter parameter) {
        return position(placeIn(parameter.method(), method -> method.parameterType(parameter.index())));
    }

    Position of(CompiledClass type, Class<? extends Annotation> annotation) {
        return position(placesOf(type).annotation(annotation.getName()));
    }

    Position of(CompiledMethod method, Class<? extends Annotation> annotation) {
        return position(placeIn(method, found -> found.annotation(annotation.getName())));
    }

    /** A place in the declaration of a method, or that of its class if the source does not have the method. */
    private Place placeIn(CompiledMethod method, Function<MethodPlaces, Place> place) {
        return placesOf(method.owner()).method(method.name(), method.index(), method.count()).map(place)
                .orElseGet(() -> placesOf(method.owner()).keyword());
    }

    private TypePlaces placesOf(CompiledClass type) {
        return places.ofType(type.sourceFile(), type.packageName(), type.names());
    }

    private static Position position(Place place) {
        return new Position(place.file(), place.line(), place.text(), place.offset());
    }
}
