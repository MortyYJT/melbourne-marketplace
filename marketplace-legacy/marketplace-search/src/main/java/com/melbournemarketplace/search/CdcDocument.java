package com.melbournemarketplace.search;

import com.fasterxml.jackson.databind.node.ObjectNode;

record CdcDocument(String id, long version, ObjectNode body) {}
