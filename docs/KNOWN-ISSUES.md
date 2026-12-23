# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## A module with a `module-info.java` file does not compile

- **Symptom:** the errors say that the package `jolt.api` is not visible. They do
  not mention `module-info.java`.
- **Cause:** Jolt and the lower modules are on the class path, which a named Java
  module cannot read.
- **Impact 4:** the module is unusable until the file is removed. **Frequency 1:**
  Jolt has its own modules, so the file is rarely added.
- **Workaround:** remove `module-info.java`.
- **Revisit:** when modules can declare what they expose.
