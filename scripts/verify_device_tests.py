"""Verify that each connected Android device actually ran the required tests."""
import sys
from pathlib import Path
from xml.etree import ElementTree


SUITE = "li.gkd.app.DevicePersistenceInstrumentedTest"
EXPECTED = {
    "downloadsPublishCompleteFilesAndCleanUpFailedWrites",
    "missingBodyRecoversAfterOfflineImportAndAiRoundTrips",
    "subscriptionSaveDeleteAndBackupImport",
    "failedBodyPublishRollsBackSubscriptionRow",
    "exposeServiceCanStartAfterApplicationInitialization",
}


def verify(directory):
    reports = sorted(directory.rglob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"No Android test reports in {directory}")
    for report in reports:
        cases = list(ElementTree.parse(report).getroot().iter("testcase"))
        passed = set()
        for case in cases:
            if case.find("error") is not None or case.find("failure") is not None:
                raise ValueError(f"{report.name}: failed test {case.get('name')}")
            if case.get("classname") == SUITE and case.find("skipped") is None:
                passed.add(case.get("name"))
        missing = EXPECTED - passed
        if missing:
            raise ValueError(f"{report.name}: missing passing tests: {', '.join(sorted(missing))}")
        print(f"{report.name}: {len(EXPECTED)} required tests passed")


if __name__ == "__main__":
    try:
        verify(Path(sys.argv[1]))
    except (OSError, ElementTree.ParseError, ValueError) as error:
        sys.exit(str(error))
