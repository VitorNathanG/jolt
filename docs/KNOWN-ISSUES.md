# Known issues

Open defects in the current code. Remove an entry when its defect is fixed.
Impact and frequency range from 0 to 10. Frequencies are estimates for local
development.

## An unreadable source repeats the parsing of other edits

While one source cannot be read, Jolt tries to read all sources again every few
milliseconds. Each attempt parses the other changed files again and keeps a processor
core busy. The same applies to a resource file that cannot be read, which also delays all other edits. Make the file readable or remove it.

Impact 2, because requests only compete for processor time until then. Frequency 1, because it needs an
unreadable file and many changed files at the same time.

## A file that vanishes during a search is reported as an error

If any file or directory in the source root vanishes at the moment in which Jolt lists it, such as a temporary file of an editor, the log
says "ERROR watching sources" and Jolt compares the sources again. A resource file is safe from this only between the search and the reading of its
attributes. A reload that finds one missing when it reads it says the same. A release or the command for tests ends with an error instead and must be
started again.

Impact 2, because a command must be repeated. Frequency 2, by an estimate, because tools that create temporary files beside sources are common,
but the moment is short.

## Thousands of resource files slow down every reload

Jolt reads the attributes of every resource file every 5 ms. With 10,000 files, this took 180 ms on one Mac, so an edit is noticed later, and one
processor is busy all the time while Jolt runs. Keep large sets of files outside of `src/main/resources`, and read them from a directory that a setting names.

Impact 4, because each edit takes some tenths of a second longer. Frequency 1, by an estimate, because few modules have that many files.

## A link that leads nowhere is not named

If a directory in the source root, or its `src`, `src/main` or `src/main/java`, is a link whose target does not exist, Jolt ignores it
without the note that it writes about other links. The same applies to `src/main/resources` and to links in it, whose files are then missing.

Impact 1, because links to directories are not followed anyway. Frequency 1, because it needs a broken link in one of these places.

## Modules that differ only in case can share an output directory

The modules `State` and `state` can exist together if the file system of the sources
distinguishes case. If that of `work/` ignores it, both have the same output directory at
startup, and the application does not start. Rename one of them. The same is expected for the tests of two modules whose main packages
differ only in case, because their generated classes are together on a class path. This was not tried. Directories or files in the
`src/main/resources` of one module whose names differ only in case are rejected in this situation.

Impact 8, because the application does not start. Frequency 1, because it needs two such
modules and two different file systems.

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

## Provided resources in large packages are compared slowly

For each source file that decides whether a provided resource is reused, a reload reads all classes in the same package
of the old and the new output. It does so twice if only the resource prevents the replacement of methods in place.

Impact 2, because the reload takes longer. Frequency 2, because it needs a package with many classes. The time was not measured.

## An error about a method of a record can have the position of the record

If a record has a method with the name of one of its components and does not declare the accessor itself, an error
about that method, such as an invalid `@Provides` method, is reported at the record.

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

## A link to a missing JSON file ends the command for tests

If a file in `src/test/resources` is a link whose target does not exist, the command ends with the exception for this file instead of
an error beside the others. Correct the link.

Impact 2, because other errors are not shown. Frequency 1, because it needs a broken link in this place.

## A conflict can name a module that has already given up the package

If one edit moves a package from one module to another, and the first one does not compile, Jolt keeps its running version. This version
still has the package, so the message about the conflict names both modules. The same applies to a resource file, whose old place in the message no longer
exists. The error of the compiler is logged before it. Fix it first.

Impact 2, because the second message is confusing. Frequency 1, because both must be in the same edit.

## Many quick reloads can be reported as versions that stay in memory

The JVM can hold classes for a few seconds after nothing in the application refers to them, probably for its JIT compiler.
If a module is recreated at least three times within that time, Jolt can report its versions as still in memory although they
are freed later. To find out, restart Jolt and recreate the module at least six times, with several seconds in between. If
the line appears again, something refers to the versions.

Impact 3, because the message starts a search for a cause that does not exist. Frequency 1, because it needs several reloads
within seconds while the application runs requests. It was observed only in a test with 200 reloads in a row.

## Two releases with similar names can share directories

On a file system that ignores case, a build of `App.jar` after one of `app.jar` uses the existing directory
`app-libraries`, but the JAR refers to `App-libraries`. On a file system that distinguishes case, the application then
reports its libraries as missing at the start. Rename the directory as in the message. The later build also replaces the generated
source of the other in `app-source`, as it does for the targets `app` and `app.jar`.

Impact 4, because the application does not start until the directory is renamed. Frequency 1, because it needs two such names,
and a build and a start on different file systems.

## A loss of power right after a download can leave a damaged library

Jolt does not wait until the disk has stored a downloaded JAR. After a loss of power, the file can be at its place without its
complete content. The next start reports that it is not the pinned file. Delete it, and Jolt downloads it again.

Impact 2, because the damaged file is recognized but must be deleted by hand. Frequency 1, because it needs a loss of power
within seconds after a download.

## The hint for an inner class of a generic class cannot be followed

If a constructor asks for a type such as `Outer<String>.Inner` of the JDK or a library and nothing provides it, the error
suggests a `@Provides` method with this result type. Jolt rejects such a method, with the message that type arguments are missing.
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

## A few errors are reported in the generated source

Jolt checks what generated code uses before it writes it. If it misses something, such as the private constructor of a record in a
library, the compiler reports the error for the generated class, with the line of its source, instead of at the declaration that causes
it. The module does not compile until it is fixed. A constructor whose type variable has a second bound with other type arguments than those of the
injected class is another example. So are two enums with the same name for settings, if one package begins with `settings` and the other with
`routes`, which are names of variables in the generated source, and an enum in such a package
whose name starts with `Jolt` or is also that of a type inside an injected interface. The last example is
a method with several bounds for a type variable, or beside overloads with related parameters, that a subinterface declares again with another name for
the variable.

Impact 4, because the place must be found from the message. Frequency 1, because all these examples are unusual.

## A reference does not show the type arguments of its interface

In development, the class of a reference implements `Port` and not `Port<String>`. A library that reads the type argument from the class of
an object, such as that of a handler for events, does not find it. In a release it gets the implementation. Use `@Direct` for such an object.

Impact 5, because the library rejects or ignores the object. Frequency 1, because few libraries read types from an object that is
injected by its interface.

## A package with the name of a class cannot always have tests

The generated source for tests writes the names of packages. A class named like the first part of a package, in the package of the tests, in the main package of their module or in
`java.lang`, hides this package. A module whose main package is `Process` or `Process.jobs` therefore cannot have tests, and neither can a class in a
package that also has a class named like the first part of a main package that it needs, such as `com`. Jolt reports both as errors. Give the
class or the package another name.

Impact 4, because something must be renamed. Frequency 1, because names of packages begin with a small letter and those of
classes with a capital one.

## Some mistakes in tests are reported in the generated source

If the elements of a list for `@CasesFrom` do not fit the parameter because of their type arguments, or generated source cannot use a
type or a constructor, such as one without a modifier in another package, the compiler reports it for the generated class, such as `VisitsTestRunner`. The message names the types, but not the line of
the test. No test of the module runs until it is fixed. The same applies to a `@Case` whose values have more than 65535 bytes. One
message of Jolt also names a wrong reason: it says that a public method must be public if its class is not.

Impact 2, because the place must be found by the name of the class. Frequency 2, because the common mistakes are found before.

## Stored test results of deleted applications stay in the work directory

`jolt.Tests` keeps the results of each source root in its own directory in `work/tests`. Those of one that no
longer exists stay there until `make clean`.

Impact 1, because only space is lost. Frequency 2, because most working directories have one application.

## A class with thousands of tests can be too large for Java

One generated method declares all tests of a class, and Java limits a method to 64 KB. By an estimate, this is enough for about 3,000
tests or values of `@Case`. The compiler then reports that the code of the generated class is too large. Divide the class, or
use `@CasesFrom` or `@JsonCases`, whose cases do not count.

Impact 4, because the tests must be divided. Frequency 1, because classes have far fewer tests.

## An interruption can reach other parts of a test

If a test ends with its thread interrupted, its teardowns start interrupted and can fail at their first blocking call. The same applies
to a repeated run by an extension, to the next test that a `@Tests` method returned, and to the next `@BeforeAll` method after one that
leaves an interruption. Jolt cannot remove the interruption there, because it could be the one of `@Limit`. Clear it in the test with
`Thread.interrupted()`. Tests of different methods do not affect each other.

Impact 4, because the failure is in the wrong place. Frequency 1, because few tests leave an interruption behind.

## Classes whose names differ only in the case of letters can disturb tests

On a file system that ignores case, such as the usual one of macOS, a class of the application, a test and a generated class can have
names like `CartTest` and `Carttest`. The test process can then find the wrong file and is expected to fail with a missing class. This
was not tried. A release rejects a class whose name differs from a generated one only in case, but tests do not. Give one of them
another name.

Impact 3, because the message does not name the cause. Frequency 1, because such names are confusing anyway.

## The manifest of a library can name a file that Jolt does not check

`Class-Path` in the manifest of a library can have an absolute path or one with `..`. If a JAR is there, Java uses it, also in tests of
applications. A change of this JAR does not run the tests again. List such a JAR as a library, or use `ALL=1` after a change.

Impact 10, because an old pass stays. Frequency 0, because no published library is known that has such a path.

## A build of Jolt during `jolt.Tests` can disturb the command

`make app-test` runs a copy of Jolt's JAR. If `jolt.Tests` is started directly from `work/jolt.jar` and a build replaces this file, the
running command can fail, or generate source with parts of both versions. Two Make commands that build Jolt at the same time also
disturb each other, because they share `work/tool-classes`, and `make app-test` can delete the copy of the JAR that another one is
about to start. Start one after the other.

Impact 4, because the command must be repeated. Frequency 2, because only people who work on Jolt itself build it often.

## Killed tests of an application leave their processes behind

If the command is ended with `kill -9`, it cannot end the processes with the tests. They run until their tests end, also beside a new
run, and can use the same database or port. End them by hand.

Impact 4, because results can be confusing until then. Frequency 1, because an ordinary interruption ends them.

## Some valid parameters of tests with cases are rejected

If a subclass overrides a test whose parameter has a type variable, such as `accepts(T value)` with `accepts(String value)`, Jolt sees
two tests and rejects the one with the variable.
Give the method in the subclass another name and the superclass no test.

Impact 3, because the tests must be written differently. Frequency 2, because generic superclasses with cases are rare.

## The report can lack the second failure of a test

If a teardown or an extension fails after the test, Jolt attaches this failure to the first one. Java ignores this for an exception
that was created without support for attached ones. The test still fails, but the report shows only its first failure.

Impact 2, because the second failure appears after the first is fixed. Frequency 1, because few exceptions are created like this.

## Tests reject the import of a main package without sources

A module can have all its classes in packages below its main package. The main package then has only generated code, which tests are compiled
without. `import com.example.shop.*` is an error in a test of such a module. The command for tests is also expected to reject an application with this
import in another module, although a release accepts it. This was not tried. Remove the import.

Impact 5, because no test runs until the import is removed. Frequency 1, because the import has no use.

## Very many modules or unusual paths can stop the tests of an application

Linux limits one argument of a process to 128 KB. By an estimate, the class path of a test process reaches this with about 400 modules.
Under a locale without Unicode, such as `POSIX`, names of tests or files with other letters may also end the command. Neither was
tried. Use fewer modules for a test, a short path, or a locale with UTF-8.

Impact 8, because no test runs. Frequency 1, because both conditions are rare.

## The report can blame the wrong part of a test

- If a process ends in the teardown of a `@Tests` method, the report names the last test that the method returned.
- If an extension repeats a `@Tests` method and an inner extension fails before the last run reaches it, the counts keep the results of the run before.
- If a test that a `@Tests` method returned never ends, the report names only the method, and not the returned tests after it.
- An object that a disabled class needs and nothing provides is an error only when the class is enabled again.
- The number of tests that did not run counts a method with cases once.
- If the process ends during a test, the report has the name of the method and the number of the case, but not its values.

The module fails in each case. Impact 2, because the output shows the rest. Frequency 2, because few tests end their process.

## A correct test can fail if an extension overlaps its runs

If an extension starts two runs of a `@Tests` method in different threads at almost the same time, Jolt can disagree with itself about
which one started last. The same happens if an outer extension gives up a run that an inner one delays, and starts another. The test can then fail although both runs were correct. If the main class is started directly, a run that did
not finish could stay unnoticed. This was not observed. Let an extension start one run after another.

Impact 5, because a correct test can fail. Frequency 1, because extensions rarely run a test in parallel.

## The main class of tests differs from the command

If a person starts `jolt.tests.TestMain` directly, a selected test that is disabled is an error, and the name `shop/` selects the module
`shop`. `make app-test` reports the disabled test and rejects the name. Without the system property `jolt.test.settings`, the main class
reads `application-test.properties` in the working directory instead of the source root, and says nothing if it is missing. Start it in the source
root, or set the property. If a test calls `Runtime.halt(0)`, the status is 0, and only the last line with the counts is missing. The status is also 0
if a shutdown hook fails after the last test. The failure is then printed after the counts.

Impact 4, because tests can fail without their settings. Frequency 1, because the main class is rarely started directly.

## Exported variables change the tests of an application

Make also takes `JOBS`, `ALL`, `ONLY` and `SILENCE` from the environment, like `SOURCE`. An exported `JOBS=max` of another tool
makes `make app-test` fail with a message about a positive number. Remove the variable from the environment.

Impact 3, because the message names the option. Frequency 1, because few people export such names.

## A wrong key in the settings for tests gives no warning

The development loop and a release warn about a key with the prefix of a record that no component reads. Tests do not. If the
component has a `@Default`, the tests use it. Compare the key with the name of the component.

Impact 3, because the wrong value must be found by hand. Frequency 2, because it needs a mistake in an optional setting.

## A handler of static code gets exceptions of only one test class

Jolt sets the default handler for uncaught exceptions anew for each test class. A handler that the application sets only once, in a
static initializer, is not called for later classes. The exceptions still fail the module.

Impact 3, because a test of this handler depends on the order of the classes. Frequency 1, because few applications set it there.

## Loops in a container and on its host can delete each other's outputs

Each start of the development loop deletes the outputs of loops whose file lock is free. Between a container and its host, or on some
network file systems, a lock may not be visible to the other side. This was not tried. Use a working directory for each side.

Impact 6, because the running loop could reject later reloads. Frequency 1, because both sides must use the same directory at the same time.
