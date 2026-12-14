"""qlog-pair.py pairs lane-named device records with the server's session-named ones by the client's source CID
(the first Initial both sides record), and names every record it cannot pair."""
import importlib.util
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("qlog_pair", os.path.join(HERE, "qlog-pair.py"))
qlog_pair = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qlog_pair)


def initial(event, scid, dcid):
    return (
        f'\x1e{{"time":2.5,"name":"quic:{event}","data":{{"header":{{"packet_type":"initial","packet_number":0,"version":"1",'
        f'"scil":16,"dcil":16,"scid":"{scid}","dcid":"{dcid}"}},"raw":{{"length":1200,"payload_length":241}},"frames":[]}}}}\n'
    )


def params(initiator, odcid):
    tail = f',"original_destination_connection_id":"{odcid}"' if odcid else ""
    return f'\x1e{{"time":0.0,"name":"quic:parameters_set","data":{{"initiator":"{initiator}","tls_cipher":"AES128_GCM"{tail},"max_idle_timeout":30000}}}}\n'


def write(directory, name, *records):
    with open(os.path.join(directory, name), "w") as f:
        f.write('\x1e{"file_schema":"urn:ietf:params:qlog:file:sequential"}\n' + "".join(records))


class QlogPairTests(unittest.TestCase):
    def test_lane_records_pair_by_the_clients_scid_and_gaps_are_named(self):
        with tempfile.TemporaryDirectory() as server, tempfile.TemporaryDirectory() as device:
            # A current server head: parameters_set without the original destination CID, then the first Initial received.
            write(server, "quiche-server-aa.sqlog", params("local", ""), initial("packet_received", "c1", "0101"))
            write(server, "quiche-server-aa_seg0002.sqlog", params("local", "0101"))
            write(server, "quiche-server-bb.sqlog", params("local", ""), initial("packet_received", "c3", "0303"))
            write(device, "conn-v4-0001.sqlog", params("local", ""), initial("packet_sent", "c1", "0101"))
            write(device, "conn-v4-0001_seg0002.sqlog", params("local", ""))
            write(device, "conn-v6-0001.sqlog", params("local", ""), initial("packet_sent", "c2", "0202"))
            write(device, "conn-v6-0002.sqlog", params("local", ""))

            rows, unclaimed = qlog_pair.pair(server, [device])

            label = os.path.basename(device)
            self.assertEqual(
                [
                    (f"{label}/conn-v4-0001", "quiche-server-aa", "0101", ""),
                    (f"{label}/conn-v6-0001", "-", "0202", "no server record with this id"),
                    (f"{label}/conn-v6-0002", "-", "-", "no first Initial or peer parameters: the handshake never started or completed"),
                ],
                rows,
            )
            self.assertEqual(["quiche-server-bb"], unclaimed)

    def test_two_connections_that_share_a_destination_cid_are_not_confused(self):
        with tempfile.TemporaryDirectory() as server, tempfile.TemporaryDirectory() as device:
            write(server, "quiche-server-aa.sqlog", initial("packet_received", "c1", "dddd"))
            write(server, "quiche-server-bb.sqlog", initial("packet_received", "c2", "dddd"))
            write(device, "conn-v4-0001.sqlog", initial("packet_sent", "c2", "dddd"))

            rows, unclaimed = qlog_pair.pair(server, [device])

            self.assertEqual("quiche-server-bb", rows[0][1])
            self.assertEqual(["quiche-server-aa"], unclaimed)

    def test_an_older_record_with_only_parameters_set_ids_still_pairs_by_destination_cid(self):
        with tempfile.TemporaryDirectory() as server, tempfile.TemporaryDirectory() as device:
            write(server, "quiche-server-aa.sqlog", params("local", "0101"))
            write(device, "conn-v4-0001.sqlog", params("local", ""), params("remote", "0101"))

            rows, unclaimed = qlog_pair.pair(server, [device])

            self.assertEqual("quiche-server-aa", rows[0][1])
            self.assertEqual([], unclaimed)


if __name__ == "__main__":
    unittest.main()
