const common = ['Melbourne', 'Carlton', 'Parkville', 'Clayton', 'Southbank', 'Box Hill', 'Docklands', 'South Yarra'];
const aliases = {
  Melbourne: 'CBD 市中心 墨尔本 墨尔本市中心', Carlton: '卡尔顿', Parkville: '墨大 墨尔本大学 帕克维尔',
  Clayton: '莫纳什 莫纳什大学 克莱顿', Southbank: '南岸', 'Box Hill': '博士山 盒子山',
  Docklands: '港区 码头区', 'South Yarra': '南雅拉', Brunswick: '布伦瑞克', Doncaster: '唐卡斯特',
  Richmond: '里士满', 'Glen Waverley': '格伦韦弗利', 'Caulfield East': '莫纳什 考菲尔德'
};

const compact = value => value.normalize('NFKC').toLowerCase().replace(/[\s.'’-]/g, '');

export function suburbIndex(places) {
  return places.map(place => {
    const name = place.name.replace(' (Vic.)', '');
    const label = name + ' ' + place.postcode;
    const terms = [label, place.postcode, ...(aliases[name] || '').split(' ')].map(compact);
    return {id:place.id, name, postcode:place.postcode, label, terms};
  });
}

export function matches(index, text) {
  const query = compact(text);
  if (!query) return common.map(name => index.find(s => s.name === name)).filter(Boolean);
  const prefix = [], other = [];
  for (const suburb of index) {
    if (suburb.terms.some(term => term.startsWith(query))) prefix.push(suburb);
    else if (suburb.terms.some(term => term.includes(query))) other.push(suburb);
  }
  return [...prefix, ...other];
}
