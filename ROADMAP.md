# Programming Model Roadmap

This is a decision log, not a fixed implementation sequence. No implementation order has been chosen.

## Design Process

- Design each item interactively before implementation. Ask focused questions about its API and semantics rather than selecting defaults.
- Treat examples below as direction, not accepted API contracts. Start coding only after the design for that item is explicitly agreed.
- Revisit deferred or excluded items only through the same interactive design process.

## Selected Next

- Middleware/interceptors; composition, ordering, scope, and reload behavior remain to be designed.
- Typed exception-to-response mapping; registration, matching, and fallback behavior remain to be designed.
- Non-singleton bean scopes, including a possible per-request scope; ownership and lifetime semantics remain to be designed.

## Implemented: HTTP Methods and Typed Bodies

- Add repeatable `@Post`, `@Put`, `@Patch`, and `@Delete`. Different route annotations may share one handler; route identity is method plus path.
- Preserve automatic `HEAD` fallback for `GET`; explicit `HEAD` and `OPTIONS` annotations remain out of scope.
- Return `405` plus `Allow` for a known path with an unsupported method. Include implicit `HEAD` when `GET` exists; configurability is deferred.
- Allow route methods to receive an optional `HttpRequest`, an optional `@Body` parameter, or both in either order.
- Use controller- or method-level `@Consumes(Codec.class)` and `@Produces(Codec.class)`, with method declarations overriding controller defaults.
- Make codecs DI-managed `BodyCodec` beans. Generated wiring passes raw bodies, media types, and complete `java.lang.reflect.Type` payload information.
- Validate request `Content-Type` and response `Accept`; return `415`, `406`, or `400` for unsupported input, unacceptable output, or decode failure.
- Make `HttpResponse<T>` an immutable fluent value with status and multi-value headers while preserving raw text, JSON, HTML, and byte response helpers.
- Give requests shared immutable headers and a raw body that is read lazily, cached once, and returned defensively.
- Keep core dependency-free and exercise the SPI with an application-local demo codec rather than bundling a general JSON or XML implementation.

## Deferred

- Path parameters
- Generated route trie
- Typed configuration binding from external settings
- DI qualifiers
- Collection injection for multiple bean implementations
- Bean lifecycle hooks

## Not Planned

- Optional constructor dependencies. Constructor dependencies remain mandatory unless this decision is revisited.
