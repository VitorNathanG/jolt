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

## Objects stay open if the JVM cannot create a thread

Replaced objects are closed in threads of their own. If the JVM cannot create one after a request, that request gets
a `500` response. If it cannot create the one of a group, the objects of that group are never closed. Later groups are still closed.

Impact 5, because threads and connections stay open until the process ends. Frequency 1, because
it needs a machine without free threads or memory.

## A connection can wait for the end of a process that was interrupted at its start

If a process gets `SIGTERM` just before it starts to serve, its port can already be open. A client can then
connect and gets no response until the process ends.

Impact 2, because the connection fails late, by default after a few seconds. Frequency 1, because the signal must arrive
within a moment.

## Kept resources in large packages are compared slowly

For each source file that decides whether a kept resource is reused, a reload reads all classes in the same package
of the old and the new output. It does so twice if only the resource prevents the replacement of methods in place.

Impact 2, because the reload takes longer. Frequency 2, because it needs a package with many classes. The time was not measured.

## An error about a method of a record can have the position of the record

If a record has a method with the name of one of its components and does not declare the accessor itself, an error
about that method, such as an invalid `@Kept` method, is reported at the record.

Impact 1, because the error is in the right file. Frequency 1, because it needs an invalid method with such a name.

## An object can be reported as open although it was closed

If the last object of a group is closed at the moment when its limit is reached, the log contains both the line
`closed` and the one that it is still closing.

Impact 1, because only the log is wrong. Frequency 1, because it needs that exact moment.

## A wrong name in a module declaration is reported as errors about libraries

If the name in a `module-info.java` differs from that of its directory and the module uses a library, the compiler reports
the types of the library as not accessible, instead of the wrong name. Correct the name.

Impact 2, because the message leads to a wrong place. Frequency 1, because it needs a wrong name in a module that uses
a library.

## A byte order mark in the list of libraries gives an unclear error

If an editor writes a byte order mark at the start of `libraries.txt`, the first line is reported as wrong although it
looks right. Save the file without the mark.

Impact 1, because the start fails with a message that hides the cause. Frequency 1, because few editors write the mark.

## A library that is removed or replaced while Jolt runs is not noticed

Jolt checks the JARs of libraries only at the start. If one disappears later, the compiler reports its packages as missing.
Restart Jolt, which downloads a removed file again and names one that was replaced.

Impact 3, because the messages hide the cause. Frequency 1, because the files are in a directory that applications do not
change.

## A broken link as the list of libraries counts as no list

If `libraries.txt` is a link whose target does not exist, the application starts without libraries, and the compiler reports
their packages as missing. Correct the link.

Impact 2, because the messages hide the cause. Frequency 1, because it needs a broken link with this name.

## Many quick reloads can be reported as versions that stay in memory

The JVM can hold classes for a few seconds after nothing in the application refers to them, probably for its JIT compiler.
If a module is recreated at least three times within that time, Jolt can report its versions as still in memory although they
are freed later. To find out, restart Jolt and recreate the module at least six times, with several seconds in between. If
the line appears again, something refers to the versions.

Impact 3, because the message starts a search for a cause that does not exist. Frequency 1, because it needs several reloads
within seconds while the application runs requests. It was observed only in a test with 200 reloads in a row.

## Two releases whose names differ only in case can share a directory of libraries

On a file system that ignores case, a build of `App.jar` after one of `app.jar` uses the existing directory
`app-libraries`, but the JAR refers to `App-libraries`. On a file system that distinguishes case, the application then
reports its libraries as missing at the start. Rename the directory as in the message.

Impact 4, because the application does not start until the directory is renamed. Frequency 1, because it needs two such names,
and a build and a start on different file systems.

## A loss of power right after a download can leave a damaged library

Jolt does not wait until the disk has stored a downloaded JAR. After a loss of power, the file can be at its place without its
complete content. The next start reports that it is not the pinned file. Delete it, and Jolt downloads it again.

Impact 2, because the damaged file is recognized but must be deleted by hand. Frequency 1, because it needs a loss of power
within seconds after a download.

## The hint for an inner class of a generic class cannot be followed

If a constructor asks for a type such as `Outer<String>.Inner` of the JDK or a library and nothing provides it, the error
suggests a `@Kept` method with this result type. Jolt rejects such a method, with the message that type arguments are missing.
Let the method return another type, or let a service own the object.

Impact 2, because one error leads to another. Frequency 1, because few libraries have such classes for objects that are kept.

## A lack of memory or stack at the start or end of a load can block calls of a cache

If the JVM has no memory or stack left exactly while `Cache.get` begins or ends a load, the load can stay registered. Calls
that wait for it, and those that arrive before it has reached the maximum age, then never return, or repeat
the result of the old load without a new one. Later calls start a new load. `remove` for the key also allows a new load, but
does not free the calls that already wait.

Impact 7, because the waiting requests never end. Frequency 1, because the error must occur in the few steps before or after
a load.

## A correct test run can fail on a busy computer

The tests of Jolt run in parallel, and the demo runs beside them. Some tests and the demo have time limits, which a pause of about one
second can exceed. A test that expects a refused connection can meet another process that got the same port in the meantime, and so can the demo.
Run `make test` again. With `make -j`, do not name another target together with `test`, because both would write the same files.

Impact 4, because the run must be repeated. Frequency 1, because it did not happen in ten runs in a row, nor on Linux with two processors.

## Some long numbers are read more slowly by a JSON codec

A `long` with 19 digits, and a `double` whose digits are more than 2^53 as one integer, such as `0.12345678901234567`, are read with the
exact conversions of the JDK. The values are correct, but the time is longer than for shorter numbers. Look at it again if a
profile shows such numbers, for example as identifiers.

Impact 1, because only time is lost. Frequency 4, because some systems use identifiers with 19 digits.

## A library record with a private constructor fails only when it is read

A `JsonCodec` checks that a record is accessible, but not its constructor. Java does not compile a public record with a private
one, but a class file can have it. Reading then fails with an `IllegalAccessError` instead of an error of the
compilation. Convert such a record by hand.

Impact 5, because the type cannot be read. Frequency 0, because no compiler is known that creates such records.
