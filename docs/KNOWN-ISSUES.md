# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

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
