// The API treats category and suburb as free text; the product offers fixed lists so that
// filters always match what sellers chose. Keys are the stored values.
export const CATEGORIES = [
  {key: 'furniture', label: 'Furniture', hue: 55},
  {key: 'electronics', label: 'Electronics', hue: 250},
  {key: 'clothing', label: 'Clothing', hue: 350},
  {key: 'books', label: 'Books', hue: 85},
  {key: 'sports', label: 'Sports & outdoors', hue: 160},
  {key: 'home', label: 'Home & garden', hue: 130},
  {key: 'kids', label: 'Kids & baby', hue: 20},
  {key: 'other', label: 'Other', hue: 290}
];

export const categoryOf = key => CATEGORIES.find(c => c.key === key) || CATEGORIES[CATEGORIES.length - 1];

export const SUBURBS = [
  'Abbotsford', 'Albert Park', 'Armadale', 'Brunswick', 'Brunswick East', 'Burwood', 'Camberwell', 'Carlton',
  'Carlton North', 'Caulfield', 'Clifton Hill', 'Collingwood', 'Coburg', 'Docklands', 'Elwood', 'Fitzroy',
  'Fitzroy North', 'Footscray', 'Glen Waverley', 'Hawthorn', 'Kensington', 'Malvern', 'Melbourne CBD', 'Northcote',
  'Prahran', 'Richmond', 'South Yarra', 'Southbank', 'St Kilda', 'Thornbury', 'Williamstown', 'Yarraville'
];
