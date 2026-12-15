package org.purpurmc.purpur.task;

import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

@Suite
@SuiteDisplayName("CPU Bar Test Suite")
@IncludeTags("Normal")
@SelectClasses({
    CpuBarTaskTest.class
})
public class CpuBarTestSuite {
}
