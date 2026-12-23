# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## A byte order mark hides a package declaration

If a source starts with a byte order mark directly before `package`, Jolt reports
that it declares no package. The compiler does not accept such a file either, but
would name the character. Save the file without the mark.

Impact 2, because only the message is misleading. Frequency 2, because few editors
write the mark.
