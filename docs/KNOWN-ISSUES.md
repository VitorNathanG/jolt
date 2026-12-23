# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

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

## A module with a `module-info.java` file does not compile

- **Symptom:** the errors say that the package `jolt.api` is not visible. They do
  not mention `module-info.java`.
- **Cause:** Jolt and the lower modules are on the class path, which a named Java
  module cannot read.
- **Impact 4:** the module is unusable until the file is removed. **Frequency 1:**
  Jolt has its own modules, so the file is rarely added.
- **Workaround:** remove `module-info.java`.
- **Revisit:** when modules can declare what they expose.
