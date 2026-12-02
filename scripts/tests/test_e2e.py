"""Cleanup uses only states and public operations allowed by the Listing contract."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import patch, call

with patch.object(sys, 'argv', ['e2e.py', 'http://example.invalid']):
    spec = importlib.util.spec_from_file_location('demo_e2e', Path(__file__).resolve().parents[1] / 'e2e.py')
    e2e = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(e2e)


class CleanupTests(unittest.TestCase):
    def test_available_is_unpublished_then_archived_with_fresh_version(self):
        with patch.object(e2e, 'call', side_effect=[{'status':'AVAILABLE','contentVersion':2}, {}, {'status':'OFFLINE','contentVersion':3}, None]) as api:
            e2e.cleanup_listing('listing-id', 'seller-token')
        self.assertEqual(api.call_args_list, [
            call('GET','/api/v1/listings/listing-id',token='seller-token'),
            call('POST','/api/v1/listings/listing-id/unpublish',{'expectedContentVersion':2},'seller-token'),
            call('GET','/api/v1/listings/listing-id',token='seller-token'),
            call('DELETE','/api/v1/listings/listing-id?expectedContentVersion=3',token='seller-token',expected=204)])

    def test_sold_draft_and_offline_are_archived_without_unpublish(self):
        for state in ['SOLD','DRAFT','OFFLINE']:
            with self.subTest(state=state), patch.object(e2e,'call',side_effect=[{'status':state,'contentVersion':4},None]) as api:
                e2e.cleanup_listing('listing-id','seller-token')
                self.assertEqual(api.call_count,2)
                self.assertEqual(api.call_args.args[0],'DELETE')

    def test_reserved_is_left_intact(self):
        with patch.object(e2e,'call',return_value={'status':'RESERVED','contentVersion':2}) as api:
            e2e.cleanup_listing('listing-id','seller-token')
            self.assertEqual(api.call_count,1)
