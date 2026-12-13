package org.dreeam.leaf.async.item;

import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

@Suite
@SuiteDisplayName("Async Item Test Suite")
@IncludeTags("Normal")
@SelectClasses({
    AsyncItemExecutorTest.class
})
public class AsyncItemTestSuite {
}
