import os
import subprocess
import sys
import tempfile
import unittest


class SearchRelevanceTests(unittest.TestCase):
    def run_bridge_script(self, script):
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_normalizes_variants_and_keeps_exclusions_off_server_query(self):
        self.run_bridge_script(r"""
import os
import json
import sys
import bridge
from types import SimpleNamespace

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
bridge.search('[2006] persona -live')
terms = {search.term for search in bridge.core.search.searches.values()}
assert terms == {'2006 persona', 'persona'}, terms
assert bridge._parse_search_query('[2006], persona!') == ('2006 persona', ())
assert bridge._search_original == '[2006] persona -live'
assert bridge._search_excluded == ('live',)
assert bridge._is_excluded_search_path(r'Music\Live Persona\track.mp3', bridge._search_excluded)
assert not bridge._is_excluded_search_path(r'Music\Persona\track.mp3', bridge._search_excluded)
attributes = SimpleNamespace(bitrate=None, length=None, vbr=False, sample_rate=None, bit_depth=None)
files = [SimpleNamespace(path=path, size=10, attributes=attributes) for path in
         (r'Music\Live Persona\live.mp3', r'Music\Persona\recording.mp3')]
bridge._search_result(SimpleNamespace(token=next(iter(bridge._search_tokens)), public_files=files,
                                      username='peer', slot_available=True, upload_speed=0, num_queued_uploads=0))
events = [json.loads(event) for event in bridge._pending]
result = next(event for event in events if event['kind'] == 'search_result')
assert [file['path'] for file in result['files']] == [r'Music\Persona\recording.mp3']
old_tokens = set(bridge._search_tokens)
bridge.search('new query -live')
assert len(bridge.core.search.searches) == 1
assert not old_tokens & bridge._search_tokens
assert {search.term for search in bridge.core.search.searches.values()} == {'new query'}
bridge.shutdown()
""")

    def test_folder_phrase_and_persona_matches_rank_above_scattered_and_unrelated_paths(self):
        self.run_bridge_script(r"""
import bridge

query = '[2006] persona'
exact = bridge._search_relevance(query, r'Music\2006 Persona\track.mp3')
reordered = bridge._search_relevance(query, r'Music\Persona 2006\track.mp3')
scattered = bridge._search_relevance(query, r'Music\Persona Collection\2006 Mix\track.mp3')
persona = bridge._search_relevance(query, r'Music\Persona\track.mp3')
unrelated = [bridge._search_relevance(query, rf'Music\{folder}\track.mp3')
             for folder in ('Divine Shadows', 'Smear Campaign', 'B-Sides')]
assert exact > reordered > scattered, (exact, reordered, scattered)
assert persona > max(unrelated), (persona, unrelated)
""")

    def test_single_year_match_is_low_relevance(self):
        self.run_bridge_script(r"""
import bridge

year_only = bridge._search_relevance('2006', r'Music\2006\track.mp3')
normal_single_term = bridge._search_relevance('persona', r'Music\Persona\track.mp3')
assert 0 < year_only < normal_single_term, (year_only, normal_single_term)
""")


if __name__ == "__main__":
    unittest.main()
