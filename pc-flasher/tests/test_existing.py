import test_flasher


def load_tests(loader, tests, pattern):
    return loader.loadTestsFromModule(test_flasher)
