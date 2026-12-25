#pragma once

#include <string>
#include <utility>
#include <vector>

// Replaces the system properties this process reports with the given name/value pairs.
// An empty list turns spoofing off again, so that the real values are reported.
void setSpoofedProperties(std::vector<std::pair<std::string, std::string>> properties);
