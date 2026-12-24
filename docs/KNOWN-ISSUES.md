# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## An unreadable source repeats the parsing of other edits

While one source cannot be read, Jolt tries to read all sources again every few
milliseconds. Each attempt parses the other changed files again, and requests wait
for it. Make the file readable or remove it.

Impact 3, because requests are slower until then. Frequency 1, because it needs an
unreadable file and many changed files at the same time.
