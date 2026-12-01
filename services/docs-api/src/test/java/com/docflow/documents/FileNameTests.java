package com.docflow.documents;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Plain-logic helpers of the documents module. */
class FileNameTests {

    @ParameterizedTest(name = "\"{0}\" -> \"{1}\"")
    @CsvSource(delimiter = '|', value = {
        "policy.pdf                 | policy.pdf",
        "  policy.pdf               | policy.pdf",
        "C:\\Users\\fred\\policy.pdf | policy.pdf",
        "/home/fred/policy.pdf      | policy.pdf",
        "folder/                    | ''",
    })
    void onlyTheLastPartOfAPathIsKept(String given, String expected) {
        assertThat(UploadService.baseName(given)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "\"{0}\" -> \"{1}\"")
    @CsvSource(delimiter = '|', value = {
        "policy      | policy",
        "100%        | 100\\%",
        "a_b         | a\\_b",
        "back\\slash | back\\\\slash",
    })
    void likeWildcardsInSearchTextMatchThemselves(String given, String expected) {
        assertThat(DocumentService.escapeLike(given)).isEqualTo(expected);
    }
}
