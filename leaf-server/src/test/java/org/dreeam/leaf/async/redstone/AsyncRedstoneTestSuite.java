package org.dreeam.leaf.async.redstone;

import org.dreeam.leaf.async.SlotRotatingPoolTest;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

@Suite
@SuiteDisplayName("Async Redstone Test Suite")
@IncludeTags("Normal")
@SelectClasses({
    SlotRotatingPoolTest.class,
    RedstoneIslandPartitionerTest.class,
    AsyncRedstoneExecutorTest.class
})
public class AsyncRedstoneTestSuite {
}
