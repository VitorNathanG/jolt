# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## An unreadable source repeats the parsing of other edits

While one source cannot be read, Jolt tries to read all sources again every few
milliseconds. Each attempt parses the other changed files again and keeps a processor
core busy. Make the file readable or remove it.

Impact 2, because requests only compete for processor time until then. Frequency 1, because it needs an
unreadable file and many changed files at the same time.

## Modules that differ only in case can share an output directory

The modules `State` and `state` can exist together if the file system of the sources
distinguishes case. If that of `work/` ignores it, both have the same output directory at
startup, and the application does not start. Rename one of them.

Impact 8, because the application does not start. Frequency 1, because it needs two such
modules and two different file systems.

## A release with too many objects fails with a stack trace

Above roughly 20,000 objects, the generated main class exceeds a limit of class files. The
build ends without a message about the cause and keeps an existing JAR.

Impact 2, because no JAR can be built, but none is damaged. Frequency 1, because few
applications have so many objects.
