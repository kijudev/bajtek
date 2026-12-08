// Tests for the C++ codecs generated from examples/network.bajt.
// Run with `just test-cpp`, which generates the header and puts it on the
// include path.

#define DOCTEST_CONFIG_IMPLEMENT_WITH_MAIN
#include <doctest/doctest.h>

#include <initializer_list>
#include <string_view>

#include "network.hpp"

using namespace bajtek;

namespace {
std::vector<std::byte> bytes(std::initializer_list<int> values) {
  std::vector<std::byte> result;
  for (int value : values) {
    result.push_back(static_cast<std::byte>(value));
  }
  return result;
}

network::text text(std::string_view s) { return {s.begin(), s.end()}; }

// Encodes a value, checks it against the expected bytes and decodes it back.
template <typename T>
T round_trip(const T &value, const std::vector<std::byte> &expected) {
  auto encoded = value.to_bytes();
  REQUIRE(encoded.has_value());
  CHECK(*encoded == expected);

  auto decoded = T::from_bytes(expected);
  REQUIRE(decoded.has_value());
  return *decoded;
}
} // namespace

TEST_CASE("structs are encoded field by field, integers little-endian") {
  network::pair_u16_text pair{0x1234, text("hi")};

  auto decoded = round_trip(pair, bytes({0x34, 0x12, 0x02, 0x00, 'h', 'i'}));
  CHECK(decoded.first == 0x1234);
  CHECK(decoded.second == text("hi"));
}

TEST_CASE("floats are encoded as their little-endian bits") {
  geometry::point2d point{1.0, -2.5};

  auto decoded = round_trip(point, bytes({
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0xf0,
                                       0x3f,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x00,
                                       0x04,
                                       0xc0,
                                   }));
  CHECK(decoded.x == 1.0);
  CHECK(decoded.y == -2.5);
}

TEST_CASE("unions are encoded as a u8 tag followed by the variant") {
  SUBCASE("first variant") {
    network::address address{network::address::v4{{127, 0, 0, 1}}};

    auto decoded = round_trip(address, bytes({0x00, 127, 0, 0, 1}));
    auto *v4 = std::get_if<network::address::v4>(&decoded.value);
    REQUIRE(v4 != nullptr);
    CHECK(v4->value == network::ipv4{127, 0, 0, 1});
  }

  SUBCASE("later variant") {
    network::message message{network::message::leave{42}};

    auto decoded = round_trip(message, bytes({0x02, 42, 0, 0, 0, 0, 0, 0, 0}));
    auto *leave = std::get_if<network::message::leave>(&decoded.value);
    REQUIRE(leave != nullptr);
    CHECK(leave->value == 42);
  }

  SUBCASE("empty variant") {
    network::option_f64 option{network::option_f64::none{}};

    auto decoded = round_trip(option, bytes({0x00}));
    CHECK(std::holds_alternative<network::option_f64::none>(decoded.value));
  }
}

TEST_CASE("nested slices are length-prefixed at every level") {
  network::chat_message chat{
      .author = 7,
      .body = text("yo"),
      .mentions = {1, 2},
      .attachments = {{text("a"), {0xff}}},
  };

  auto decoded = round_trip(
      chat, bytes({
                7, 0, 0,   0,   0,    0, 0, 0, // author
                2, 0, 'y', 'o',                // body
                2, 0, 0,   0,                  // mentions length
                1, 0, 0,   0,   0,    0, 0, 0, 2, 0,
                0, 0, 0,   0,   0,    0, 1, 0, 0, 0, // attachments length
                1, 0, 'a',                           // first
                1, 0, 0,   0,   0xff,                // second
            }));

  CHECK(decoded.author == 7);
  CHECK(decoded.body == text("yo"));
  CHECK(decoded.mentions == network::vec_u64{1, 2});
  REQUIRE(decoded.attachments.size() == 1);
  CHECK(decoded.attachments[0].first == text("a"));
  CHECK(decoded.attachments[0].second == network::vec_u8{0xff});
}

TEST_CASE("a whole packet survives a round trip") {
  network::packet packet{
      .header =
          {
              .magic = {'B', 'J', 'T', 'K'},
              .version = 1,
              .flags = 0b101,
              .sequence = 1000,
              .source = {network::address{network::address::v6{}}, 8080},
          },
      .payload = network::message{network::message::join{{
          .id = 99,
          .name = text("kiju"),
          .avatar = {network::option_vec_u8::some{{1, 2, 3}}},
          .location = {network::option_f64::none{}},
          .position = {geometry::point::spatial{{1.0, 2.0, 3.0}}},
      }}},
      .checksum = {std::byte{0xde}, std::byte{0xad}, std::byte{0xbe},
                   std::byte{0xef}},
  };

  auto encoded = packet.to_bytes();
  REQUIRE(encoded.has_value());

  auto decoded = network::packet::from_bytes(*encoded);
  REQUIRE(decoded.has_value());
  CHECK(decoded->header.magic == packet.header.magic);
  CHECK(decoded->header.version == 1);
  CHECK(decoded->header.flags == 0b101);
  CHECK(decoded->header.sequence == 1000);
  CHECK(decoded->header.source.port == 8080);
  CHECK(std::holds_alternative<network::address::v6>(
      decoded->header.source.host.value));
  CHECK(decoded->checksum == packet.checksum);

  auto *join = std::get_if<network::message::join>(&decoded->payload.value);
  REQUIRE(join != nullptr);
  CHECK(join->value.id == 99);
  CHECK(join->value.name == text("kiju"));

  auto *avatar =
      std::get_if<network::option_vec_u8::some>(&join->value.avatar.value);
  REQUIRE(avatar != nullptr);
  CHECK(avatar->value == network::vec_u8{1, 2, 3});

  CHECK(std::holds_alternative<network::option_f64::none>(
      join->value.location.value));

  auto *spatial =
      std::get_if<geometry::point::spatial>(&join->value.position.value);
  REQUIRE(spatial != nullptr);
  CHECK(spatial->value.x == 1.0);
  CHECK(spatial->value.y == 2.0);
  CHECK(spatial->value.z == 3.0);

  // Encoding is canonical, so encoding the decoded value gives the same bytes.
  CHECK(decoded->to_bytes() == encoded);
}

TEST_CASE("decoding rejects malformed input") {
  SUBCASE("input that ends early") {
    auto decoded = network::pair_u16_text::from_bytes(
        bytes({0x34, 0x12, 0x02, 0x00, 'h'}));
    REQUIRE_FALSE(decoded.has_value());
    CHECK(decoded.error() == error::unexpected_end);
  }

  SUBCASE("a slice length longer than the input") {
    auto decoded =
        network::pair_u16_text::from_bytes(bytes({0x00, 0x00, 0xff, 0xff}));
    REQUIRE_FALSE(decoded.has_value());
    CHECK(decoded.error() == error::unexpected_end);
  }

  SUBCASE("trailing bytes") {
    auto decoded =
        network::message::from_bytes(bytes({0x02, 42, 0, 0, 0, 0, 0, 0, 0, 0}));
    REQUIRE_FALSE(decoded.has_value());
    CHECK(decoded.error() == error::trailing_bytes);
  }

  SUBCASE("a union tag with no variant") {
    auto decoded = network::message::from_bytes(bytes({0x05}));
    REQUIRE_FALSE(decoded.has_value());
    CHECK(decoded.error() == error::invalid_tag);
  }

  SUBCASE("bits set past the size of a (bits N)") {
    network::header header{};
    header.flags = 0b111;
    auto valid = header.to_bytes();
    REQUIRE(valid.has_value());

    auto invalid = *valid;
    invalid[5] =
        std::byte{0b1000}; // flags come after magic (4) and version (1)
    auto decoded = network::header::from_bytes(invalid);
    REQUIRE_FALSE(decoded.has_value());
    CHECK(decoded.error() == error::invalid_bits);
  }
}

TEST_CASE("encoding rejects values the wire format cannot hold") {
  SUBCASE("a slice longer than its length type can count") {
    network::pair_u16_text pair{0, network::text(65536, 'x')};

    auto encoded = pair.to_bytes();
    REQUIRE_FALSE(encoded.has_value());
    CHECK(encoded.error() == error::too_long);
  }

  SUBCASE("bits set past the size of a (bits N)") {
    network::header header{};
    header.flags = 0b1000;
    auto encoded = header.to_bytes();
    REQUIRE_FALSE(encoded.has_value());
    CHECK(encoded.error() == error::invalid_bits);
  }
}
