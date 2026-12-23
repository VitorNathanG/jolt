# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## A module without Jolt annotations prevents startup

- **Symptom:** startup ends with `ClassNotFoundException: <module>.JoltModuleBootstrap`.
  Adding such a module to a running application rejects the reload, and every
  other edit waits.
- **Cause:** the annotation processor generates a bootstrap only for modules that
  use Jolt annotations, but activation requires one from every module.
- **Impact 8:** the application does not start. **Frequency 4:** modules that hold
  only utilities or data types are common.
- **Workaround:** keep at least one annotated class in the module.
- **Revisit:** before other work on the module model. It must first be decided
  whether these modules receive an empty bootstrap or a clear error.

## An incomplete request body blocks requests and reloads

- **Symptom:** while a client has sent only part of a body that a handler reads,
  no other request is answered and no edit is applied. Both resume when the
  client finishes or disconnects.
- **Cause:** the body is read during dispatch, which holds the lock shared by all
  requests and reloads. The read has no time limit.
- **Impact 8:** the whole application stops responding. **Frequency 2:** local
  clients rarely stall during a body.
- **Workaround:** close the stalled client.
- **Revisit:** when requests stop sharing the reload lock, or if Jolt accepts
  connections from other machines.

## An `Error` thrown by a handler leaves the request without a response

- **Symptom:** the client waits until its own timeout after a handler throws, for
  example, `AssertionError`. Jolt logs no failed request. Other requests work.
- **Cause:** the HTTP adapter turns only `Exception` into a 500 response.
- **Impact 5:** the request hangs and its cause is not logged by Jolt.
  **Frequency 3:** assertions and linkage errors occur occasionally in development.
- **Workaround:** throw an `Exception` from handlers.
- **Revisit:** with the next change to HTTP error handling. It must be decided
  whether a fatal JVM error in a handler ends the process, as it does in a reload.

## Checked exceptions are reported in generated code

- **Symptom:** a service constructor that declares a checked exception causes a
  compilation error in `JoltModuleBootstrap.java`, not in the service.
- **Cause:** the processor does not check `throws` clauses, and the generated call
  neither handles nor declares the exception.
- **Impact 3:** the message names the type but not the declaration to change.
  **Frequency 4:** constructors that open files or connections often declare one.
- **Workaround:** catch the exception and throw an unchecked one.
- **Revisit:** with the next change to processor diagnostics.
