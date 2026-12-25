package jolt.test;

/**
 * A test for an extension.
 *
 * @param type the name of its class as in a selection, so with its package only if that is not the main package of the module
 * @param method the method with the test
 * @param name the name in the report, with the arguments of a case
 */
public record TestInfo(String type, String method, String name) {}
